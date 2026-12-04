package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The XFS project-quota kind's operations against a REAL XFS filesystem mounted with prjquota: the half
 * {@code VolumeOperationsTest} structurally cannot prove (the kernel enforcing the limit, the report counting the
 * folder, the copy keeping its files, a put-back folder keeping its project).
 *
 * AIDEV-NOTE: the filesystem is a loop file the test makes, mounts and removes itself on the btrfs live host, reached
 * over plain ssh as root as BtrfsVolumeLiveTest reaches it: what is under test is the operations, never an enrolled
 * server. A host without xfsprogs is a visible skip of the REMOTE_HOST need, never a pass.
 */
@Tag("slow")
class XfsVolumeLiveTest {

    /** The live host; override with {@code -Dhohenheim.live.xfs.host=user@host}. */
    private static final String HOST = System.getProperty("hohenheim.live.xfs.host",
        System.getProperty("hohenheim.live.btrfs.host", "root@10.47.1.99"));

    private static String base;
    private static String root;
    private static HostShell shell;

    @BeforeAll
    static void setUp() {
        shell = (script, timeoutSeconds) -> ssh(script);

        HostShell.Result reachable = shell.run("echo ok");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no ssh to " + HOST + ": " + reachable.text());
        HostShell.Result tools = shell.run("command -v mkfs.xfs && command -v xfs_quota && command -v xfs_io"
            + " && [ \"$(id -u)\" = 0 ]");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, tools.ok(),
            HOST + " has no xfsprogs or is not reached as root: " + tools.text());

        base = "/var/tmp/hohenheim-xfs-livetest-" + UUID.randomUUID();
        root = base + "/fast";
        HostShell.Result made = shell.run("mkdir -p " + HostShell.quote(root) + " && truncate -s 320M "
            + HostShell.quote(base + "/fast.img") + " && mkfs.xfs -q " + HostShell.quote(base + "/fast.img")
            + " && mount -o loop,prjquota " + HostShell.quote(base + "/fast.img") + " " + HostShell.quote(root));
        LiveLane.require(LiveLane.Need.REMOTE_HOST, made.ok(), "could not mount an XFS loop file with prjquota: "
            + made.text());
    }

    /** Removes exactly what this test made: its mount, then its folder. */
    @AfterAll
    static void tearDown() {
        if (shell == null || base == null) {
            return;
        }
        shell.run("umount " + HostShell.quote(root) + " 2>/dev/null; rm -rf " + HostShell.quote(base));
    }

    /**
     * A folder's whole life on a real XFS area: its own project, a limit the kernel enforces, its use read off the
     * quota, a copy that keeps its files, a put back that keeps its project, and a remove that takes the limit away.
     */
    @Test
    void anXfsFolderIsAProjectWithAnEnforcedLimitAndAConsistentCopy() {

        // 1. The probe recognises the mount as the XFS project-quota kind, at its own mount point.
        VolumeBackends.Detection detection = VolumeBackends.probeRoot(shell, root, true);
        assertThat(List.of(detection.backend(), detection.mountedAt(root)))
            .as("step 1: a real XFS prjquota mount is the kind, mounted at its root")
            .containsExactly(HostFixtures.xfs(), true);

        // 1b. (Merlina, 2026-12-04) The privileged helper's OWN text makes the area's first folders, a project each. A
        //     controller that is not root asks the helper, whose shell runs under errexit with globbing off; version
        //     4 ended there without a word on a folder that had no project yet.
        String helper = "bash -c " + HostShell.quote(HostFixtures.helperFor(root)) + " hohenheim-helper volume-create ";
        HostShell.Result firstByHelper = shell.run(helper + HostShell.quote(root + "/5/db"));
        HostShell.Result secondByHelper = shell.run(helper + HostShell.quote(root + "/6/db"));
        assertThat(List.of(firstByHelper.ok(), secondByHelper.ok(), projectOf(root + "/5/db"),
                projectOf(root + "/6/db")))
            .as("step 1b: THE ASSERTION, the helper gives an area's first folder a project and the next folder"
                + " another: " + firstByHelper.text() + " " + secondByHelper.text())
            .containsExactly(true, true, "100000", "100001");

        VolumeOperations xfs = VolumeOperations.forBackend(HostFixtures.xfs(), shell);
        String folder = root + "/7/db";
        String other = root + "/8/db";

        // 2. CREATE makes the folder with a project id of its own; a second folder gets another one.
        assertThat(xfs.create(folder)).as("step 2: made").isTrue();
        assertThat(xfs.create(other)).as("step 2: the second made").isTrue();
        String first = projectOf(folder);
        assertThat(List.of(first.isEmpty() || "0".equals(first), first.equals(projectOf(other))))
            .as("step 2: THE ASSERTION, each folder a project of its own").containsExactly(false, false);
        assertThat(xfs.create(folder)).as("step 2: a repeated create keeps it").isFalse();
        assertThat(projectOf(folder)).as("step 2: and its project").isEqualTo(first);

        // 3. The limit is ENFORCED by the kernel: a write past it fails, one below it lands.
        xfs.setQuota(folder, 1024L * 1024);
        HostShell.Result past = shell.run("dd if=/dev/zero of=" + HostShell.quote(folder + "/big")
            + " bs=1M count=3 conv=fsync 2>&1");
        assertThat(past.ok()).as("step 3: THE ASSERTION, a write past the limit fails").isFalse();
        shell.run("rm -f " + HostShell.quote(folder + "/big"));
        HostShell.Result below = shell.run("dd if=/dev/urandom of=" + HostShell.quote(folder + "/data")
            + " bs=256K count=1 conv=fsync 2>&1");
        assertThat(below.ok()).as("step 3: a write below it lands: " + below.text()).isTrue();

        // 4. Its use is read off the quota, never a walk: the bytes it holds.
        long used = xfs.usage(folder);
        assertThat(used).as("step 4: THE ASSERTION, the quota counts the folder")
            .isBetween(256L * 1024, 1024L * 1024);

        // 5. A copy in the area's snapshot tree keeps its files; the folder put back from it keeps its project, so its
        //    limit and its report stay its own.
        String copy = xfs.snapshot(folder, "backup");
        shell.run("rm -f " + HostShell.quote(folder + "/data"));
        xfs.revert(folder, copy);
        assertThat(List.of(shell.run("test -f " + HostShell.quote(folder + "/data")).ok(), projectOf(folder)))
            .as("step 5: THE ASSERTION, put back with its file and its project")
            .containsExactly(true, first);
        assertThat(xfs.usage(folder)).as("step 5: counted again under its own project").isEqualTo(used);
        xfs.deleteSnapshot(copy);
        assertThat(shell.run("test -e " + HostShell.quote(copy)).ok()).as("step 5: the copy is gone").isFalse();

        // 5b. A put-back whose copy fails (here its folder's parent takes no new entry) leaves the folder as it was,
        //     every file still in it: the copy is made beside it and swapped in, never written over an emptied one.
        String again = xfs.snapshot(folder, "again");
        shell.run("touch " + HostShell.quote(folder + "/kept"));
        String parent = root + "/7";
        shell.run("xfs_io -c 'chattr +i' " + HostShell.quote(parent));
        Throwable failed;
        try {
            failed = catchThrowable(() -> xfs.revert(folder, again));
        } finally {
            shell.run("xfs_io -c 'chattr -i' " + HostShell.quote(parent));
        }
        assertThat(List.of(failed != null, shell.run("test -f " + HostShell.quote(folder + "/data")
                + " && test -f " + HostShell.quote(folder + "/kept")).ok(), projectOf(folder)))
            .as("step 5b: THE ASSERTION, refused, the folder with every file and its project as it was")
            .containsExactly(true, true, first);
        xfs.deleteSnapshot(again);

        // 6. DESTROY removes the folder and takes its project's limit away.
        xfs.destroy(folder);
        assertThat(shell.run("test -e " + HostShell.quote(folder)).ok()).as("step 6: gone").isFalse();
        HostShell.Result limit = shell.run("xfs_quota -x -c 'report -p -b -N -n' " + HostShell.quote(root));
        assertThat(limit.text().lines().filter(line -> line.startsWith("#" + first + " ")).map(line ->
                line.trim().split("\\s+")[3]).findFirst().orElse("0"))
            .as("step 6: THE ASSERTION, its project keeps no limit").isEqualTo("0");
        xfs.destroy(other);
    }

    private static @NonNull String projectOf(@NonNull String folder) {
        return shell.run("xfs_io -c lsproj " + HostShell.quote(folder) + " | sed -n 's/^projid = //p'").text().trim();
    }

    /** One ssh round trip; the same argv shape {@code HostShell} builds for an ssh host. */
    private static HostShell.@NonNull Result ssh(@NonNull String script) {
        List<String> argv = List.of("ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=10",
            "-o", "StrictHostKeyChecking=accept-new", HOST, "sh", "-c", HostShell.quote(script));
        try {
            ProcessOutcome outcome = Subprocess.of(argv).mergeStderr().timeout(Duration.ofSeconds(60)).runChecked();
            if (outcome.termination() == Termination.TIMED_OUT) {
                return new HostShell.Result(1, "the ssh command timed out");
            }
            return new HostShell.Result(outcome.exitCode(), outcome.stdout().text().trim());
        } catch (IOException failed) {
            return new HostShell.Result(1, String.valueOf(failed.getMessage()));
        }
    }
}
