package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HostStorage#read(HostShell)} against a REAL server's own tools and kernel: the half StorageHealthJourneyTest's
 * recorded output cannot prove, that the lines run there and print what the parsers read. Read only; it leaves
 * nothing behind.
 *
 * AIDEV-NOTE: the default host (a test server of the btrfs twins) has btrfs and neither ZFS, md nor smartctl, so
 * this proves the side-by-side, time-bounded read live, the btrfs verdict against the kernel's own counters and that a
 * missing smartctl reads as not known on every drive and why; ZFS, md and a real SMART verdict are proven from
 * recorded output only.
 */
@Tag("slow")
class StorageHealthLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The server read; override with {@code -Dhohenheim.live.storage.host=user@host}. */
    private static final String HOST = System.getProperty("hohenheim.live.storage.host", "root@10.47.1.99");

    @Test
    void aServersStorageReadsFromItsOwnToolsAndNothingUnknownReadsHealthy() {
        HostShell shell = HostFixtures.plainSsh(HOST);
        HostShell.Result reachable = shell.run("echo ok");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no ssh to " + HOST + ": " + reachable.text());
        String facts = shell.run("ls /sys/fs/btrfs | grep -c -- - ; cat /sys/fs/btrfs/*/devinfo/*/error_stats"
            + " /sys/fs/btrfs/*/devinfo/*/missing 2>/dev/null | awk '{s += $NF} END {print s + 0}';"
            + " command -v smartctl >/dev/null && echo smartctl;"
            + " lsblk -dn -o NAME,TYPE | awk '$2 == \"disk\" {print $1}' | grep -Ev '^(zram|ram|nbd|zd)[0-9]+$'").text();
        List<String> lines = new ArrayList<>(Arrays.asList(facts.split("\n")));
        int filesystems = Integer.parseInt(lines.remove(0).trim());
        long counted = Long.parseLong(lines.remove(0).trim());
        boolean smartctl = lines.remove("smartctl");

        // 1. The read runs to its end over the real shell, every source answering in time.
        HostStorage.Read read = HostStorage.read(shell);
        assertThat(read).as("step 1: the read ran to its end on " + HOST).isNotNull();
        List<StorageDevice> devices = HostStorage.merged(null, read);
        assertThat(read.answers().get(StorageHealthSources.BTRFS.id()).answered())
            .as("step 1: the btrfs source answered").isTrue();

        // 2. Every mounted btrfs filesystem is judged from the kernel's counters: healthy while they and the missing
        //    flags add up to nothing, degraded otherwise.
        List<StorageDevice> btrfs = devices.stream()
            .filter(device -> device.source().equals(StorageHealthSources.BTRFS.id())).toList();
        assertThat(btrfs).as("step 2: one row per mounted btrfs filesystem").hasSize(filesystems)
            .allSatisfy(device -> assertThat(device.state()).as("step 2: its verdict")
                .isEqualTo(counted == 0 ? StorageHealth.HEALTHY : StorageHealth.DEGRADED));

        // 3. Every whole disk has a SMART row; without smartctl each says not known because the tool is missing.
        List<StorageDevice> drives = devices.stream()
            .filter(device -> device.source().equals(StorageHealthSources.SMART.id())).toList();
        assertThat(drives).extracting(StorageDevice::name).as("step 3: one row per whole disk")
            .containsExactlyElementsOf(lines);
        if (!smartctl) {
            assertThat(drives).as("step 3: no smartctl, so not known on every drive, and why").allSatisfy(device -> {
                assertThat(device.state()).isEqualTo(StorageHealth.NOT_KNOWN);
                assertThat(device.reason()).isEqualTo(StorageDevice.NotKnown.TOOL_MISSING);
                assertThat(device.tool()).isEqualTo("smartctl");
            });
        }
    }
}
