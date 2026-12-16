package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.MicrocopyText;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A shared folder's place is its machine's, on real kernel code: one throwaway Incus virtual machine on the test server
 * holding a Btrfs storage area with the REAL helper installed into it by install-host.sh, and two server records of
 * that one machine, as every Incus host is (its Docker record and its Incus record, R2 defect 1): the second record is
 * refused a folder of the first one's name and the first folder's files stay whole; a folder whose directory went is
 * removed saying so, its number given back; a folder removed as usual takes its directory with it.
 *
 * AIDEV-NOTE: the machine and its volume are named {@code kr1-<random>} and deleted at the end, also when a step fails.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a virtual machine; runs only when asked for by class
class SharedFoldersLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String ROOT = "/srv/hoh-volumes";
    private static final String TARDIS = ROOT + "/shared/tardis";

    private static LiveIncusHost daystrom;
    private static String vm;
    private static HostShell shell;

    @Test
    void aFoldersPlaceIsItsMachinesOnRealKernelCode() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        vm = "kr1-" + UUID.randomUUID().toString().substring(0, 8);
        shell = daystrom.guestShell(vm);
        daystrom.launchMachine(vm, "4GiB", "btrfs-progs sudo acl attr", "b1");

        // 1. The Btrfs area, and the real installer's helper over it.
        in("set -e; d=$(lsblk -dnr -o NAME,SERIAL | awk '$2 == \"incus_b1\" { print $1 }'); mkfs.btrfs -q -f /dev/$d;"
            + " mkdir -p " + ROOT + "; mount /dev/$d " + ROOT, 120);
        daystrom.installHelper(vm, "--volume-root " + ROOT);

        HostShell.Shells before = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        String incusName = vm + "-incus";
        HostShell.SHELLS.install(row -> row != null && (vm.equals(row.get(HostModel.NAME))
            || incusName.equals(row.get(HostModel.NAME))) ? shell : real.of(row));
        String savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, ROOT);
        try {
            Db.run(APP.database(), () -> {
                try {
                    journey(incusName);
                } catch (IOException failed) {
                    throw new IllegalStateException(failed);
                }
            });
        } finally {
            HostShell.SHELLS.restoreInstalled(before);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
        }
    }

    private static void journey(@NonNull String incusName) throws IOException {
        // 2. The machine's two records, as an Incus host has them, each its first area on the Btrfs root; a folder
        //    made on the Docker one as an operator makes it, its group from the machine's ledger, a file in it.
        Row docker = record(vm, HostModel.RUNTIME_DOCKER);
        Row incus = record(incusName, HostModel.RUNTIME_INCUS);
        assertThat(List.of(ServerMachines.sameMachine(docker, incus), StorageAreas.first(incus).root()))
            .as("step 2: one machine, two records, one area").containsExactly(true, ROOT);
        Row tardis = folder(docker, "tardis");
        int group = tardis.get(SharedFolderModel.GROUP_ID);
        in("echo frames > " + TARDIS + "/film.mkv", 30);
        String held = "2775 " + group + "\nframes";
        assertThat(in("stat -c '%a %g' " + TARDIS + "; cat " + TARDIS + "/film.mkv", 30))
            .as("step 2: the folder with its group, its file").isEqualTo(held);

        // 3. THE ASSERTION (R2 defect 1): the Incus record is refused a folder of that name, in words naming the folder
        //    holding the place; nothing is made, and the first folder's files and group stay whole.
        Throwable refused = catchThrowable(() -> folder(incus, "tardis"));
        assertThat(refused).as("step 3: refused").isInstanceOf(Violations.class);
        String said = MicrocopyText.say(((Violations) refused).all().getFirst().message());
        System.out.println("=== step 3: " + said);
        assertThat(said).as("step 3: THE ASSERTION, naming the folder that holds the place")
            .contains(TARDIS + " on this machine is already the place of shared folder").contains("tardis of server "
                + vm);
        assertThat(List.of(Models.get(SharedFolderModel.class).findNamed(incus.get(HostModel.ID), "tardis") == null,
                in("stat -c '%a %g' " + TARDIS + "; cat " + TARDIS + "/film.mkv", 30)))
            .as("step 3: THE ASSERTION, no folder on the Incus record, the files and group whole on disk")
            .containsExactly(true, held);

        // 4. A folder whose directory went by hand is removed saying so, never claiming it removed anything, and its
        //    number goes back to the machine's ledger.
        Row vanished = folder(docker, "vanished");
        String vanishedPath = ROOT + "/shared/vanished";
        in("btrfs subvolume delete " + vanishedPath + " >/dev/null", 60);
        List<String> told = OperationTold.around(() -> HardDeletes.row(Models.get(SharedFolderModel.class),
            vanished)).told().stream().map(MicrocopyText::say).toList();
        System.out.println("=== step 4: " + told);
        assertThat(told).as("step 4: THE ASSERTION, said gone before")
            .contains("vanished: its folder " + vanishedPath + " was no longer there, so nothing was removed on the"
                + " server.");
        assertThat(StorageAreas.operations(docker, StorageAreas.first(docker)).sharedGroups())
            .as("step 4: its number given back, the first folder's kept").doesNotContainKey(vanishedPath)
            .containsEntry(TARDIS, group);

        // 5. The first folder removed as usual takes its directory and files with it: nothing is said beside it.
        List<String> gone = OperationTold.around(() -> HardDeletes.row(Models.get(SharedFolderModel.class),
            tardis)).told().stream().map(MicrocopyText::say).toList();
        assertThat(List.of(gone, in("[ -e " + TARDIS + " ] && echo there || echo gone", 30)))
            .as("step 5: removed with its files").containsExactly(List.of(), "gone");
        HardDeletes.row(Models.get(HostModel.class), incus);
        HardDeletes.row(Models.get(HostModel.class), docker);
    }

    /** @return a server record of the machine, its first area's kind Btrfs */
    private static @NonNull Row record(@NonNull String name, @NonNull String runtime) {
        Row server = Models.get(HostModel.class).createEmptyRow();
        server.set(HostModel.NAME, name);
        server.set(HostModel.RUNTIME, runtime);
        server.set(HostModel.MODE, HostModel.MODE_SSH);
        Models.get(HostModel.class).save(server);
        HostFixtures.setVolumeRootKind(server.get(HostModel.ID), HostFixtures.btrfs());
        return Objects.requireNonNull(Models.get(HostModel.class).findByName(name));
    }

    /** @return a shared folder made on the server's first area as an operator makes one */
    private static @NonNull Row folder(@NonNull Row server, @NonNull String name) {
        Row folder = Models.get(SharedFolderModel.class).createEmptyRow();
        folder.set(SharedFolderModel.SERVER_ID, server.get(HostModel.ID));
        folder.set(SharedFolderModel.NAME, name);
        Models.get(SharedFolderModel.class).save(folder);
        return Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), name));
    }

    @AfterAll
    static void tearDown() {
        if (vm != null) {
            System.out.println("KR1 LEFT " + vm + ": " + daystrom.removeGuest(vm, vm + "-b1"));
        }
    }

    /** @return what a script printed in the machine as root, trimmed; failing the test with its words otherwise */
    private static @NonNull String in(@NonNull String script, long timeoutSeconds) {
        return daystrom.guestRun(vm, script, timeoutSeconds);
    }
}
