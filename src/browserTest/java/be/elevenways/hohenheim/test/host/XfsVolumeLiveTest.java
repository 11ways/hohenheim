package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.host.XfsVolumeOperations;
import be.elevenways.hohenheim.test.live.LiveLane;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The XFS project-quota kind's operations against a REAL XFS filesystem mounted with prjquota: the half
 * {@code VolumeOperationsTest} structurally cannot prove (the kernel enforcing the limit, the report counting the
 * folder, a folder whose walk finished not walked again and a walk cut off left unrecorded, the copy keeping its
 * files, a put-back folder keeping its project).
 *
 * AIDEV-NOTE: the filesystem is a loop file the test makes, mounts and removes itself on the btrfs live host, reached
 * over plain ssh as root as BtrfsVolumeLiveTest reaches it: what is under test is the operations, never an enrolled
 * server. A host without xfsprogs is a visible skip of the REMOTE_HOST need, never a pass.
 */
@Tag("slow")
class XfsVolumeLiveTest {

    /** The live host: {@code -Dhohenheim.live.xfs.host} or {@code .btrfs.host}, else the enrolled test server. */
    private static String host;

    private static String base;
    private static String root;
    private static HostShell shell;

    @BeforeAll
    static void setUp() {
        LiveTestServer.Reached live = LiveTestServer.overSsh("hohenheim.live.xfs.host", "hohenheim.live.btrfs.host");
        shell = live.shell();
        host = live.target();

        HostShell.Result tools = shell.run("command -v mkfs.xfs && command -v xfs_quota && command -v xfs_io"
            + " && [ \"$(id -u)\" = 0 ]");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, tools.ok(),
            host + " has no xfsprogs or is not reached as root: " + tools.text());

        base = "/var/tmp/hohenheim-xfs-livetest-" + UUID.randomUUID();
        root = base + "/fast";
        HostShell.Result made = shell.run("mkdir -p " + HostShell.quote(root) + " && truncate -s 320M "
            + HostShell.quote(base + "/fast.img") + " && mkfs.xfs -q " + HostShell.quote(base + "/fast.img")
            + " && mount -o loop,prjquota " + HostShell.quote(base + "/fast.img") + " " + HostShell.quote(root));
        LiveLane.require(LiveLane.Need.REMOTE_HOST, made.ok(), "could not mount an XFS loop file with prjquota: "
            + made.text());
        // The helper's text is a file on the host: as one argument it is past the kernel's limit for one (128 KiB).
        String file = HostShell.quote(base + "/helper");
        HostShell.Result written = shell.runGiving("umask 077; cat > " + file + " && chmod 0700 " + file,
            HostFixtures.helperFor(root), HostShell.TIMEOUT_SECONDS);
        assertThat(written.ok()).as("the helper's text written on the host: " + written.text()).isTrue();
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
        String helper = "bash " + HostShell.quote(base + "/helper") + " volume-create ";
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

        // 2b. (XF1, Gobelijn 2026-12-18) A folder whose walk FINISHED is not walked again, by both texts. A folder that
        //     held files before it had a project (adopted) is walked once and recorded; the repeated create walks
        //     nothing (no file's change time moves) and takes no time that grows with its files.
        List<Long> took = new ArrayList<>();
        VolumeOperations measured = VolumeOperations.forBackend(HostFixtures.xfs(), (script, seconds) ->
            timed(script, seconds, took));
        for (String adopted : List.of(root + "/9/data", root + "/10/data")) {
            boolean byHelper = adopted.endsWith("/10/data");
            fill(adopted, FILES);
            took.clear();
            boolean made = byHelper ? helped(helper, adopted, took) : measured.create(adopted);
            long walkMs = took.stream().mapToLong(Long::longValue).sum();
            String id = projectOf(adopted);
            String changed = changeTimeOf(adopted + "/9/" + (FILES / 10));
            took.clear();
            boolean again = byHelper ? helped(helper, adopted, took) : measured.create(adopted);
            long repeatMs = took.stream().mapToLong(Long::longValue).sum();
            String text = byHelper ? "helper" : "controller";
            System.out.println("XF1 " + text + ": " + FILES + " files, first create " + walkMs + " ms, repeated "
                + repeatMs + " ms");
            assertThat(List.of(made, inodesOf(id), recordOf(adopted).equals(id + " " + inodeOf(adopted))))
                .as("step 2b (" + text + "): the adopted folder walked whole and recorded")
                .containsExactly(byHelper, 1L + 10 + FILES, true);
            assertThat(List.of(again, changeTimeOf(adopted + "/9/" + (FILES / 10)).equals(changed),
                    repeatMs < walkMs))
                .as("step 2b (" + text + "): THE ASSERTION, the repeated create walks nothing: " + walkMs
                    + " ms, then " + repeatMs + " ms")
                .containsExactly(byHelper, true, true);
        }

        // 2c. What is made in a recorded folder, or moved into it from another project (the kernel refuses the rename,
        //     so mv copies), is its project's by itself: the kernel counts it without a walk.
        String recorded = root + "/9/data";
        String id = projectOf(recorded);
        long before = inodesOf(id);
        HostShell.Result grown = shell.run("mkdir " + HostShell.quote(recorded + "/later") + " && dd if=/dev/urandom of="
            + HostShell.quote(recorded + "/later/file") + " bs=64K count=1 conv=fsync 2>&1 && : > "
            + HostShell.quote(root + "/10/data/moved") + " && mv " + HostShell.quote(root + "/10/data/moved") + " "
            + HostShell.quote(recorded + "/later/moved"));
        assertThat(List.of(grown.ok(), inodesOf(id) - before, projectOf(recorded + "/later/moved")))
            .as("step 2c: THE ASSERTION, a folder, a file and a file moved in, counted under its project: "
                + grown.text())
            .containsExactly(true, 3L, id);

        // 2d. A walk KILLED midway (a timeout, as on 2026-12-18) leaves the top folder stamped and files below it not,
        //     and NO record; the next create walks it whole and records it. Both texts.
        for (String cut : List.of(root + "/11/data", root + "/12/data")) {
            boolean byHelper = cut.endsWith("/11/data");
            fill(cut, CUT_FILES);
            if (byHelper) {
                shell.run(cutOff(helper + HostShell.quote(cut), cut));
            } else {
                VolumeOperations cutting = VolumeOperations.forBackend(HostFixtures.xfs(), (script, seconds) ->
                    shell.run(script.contains("project -s") ? cutOff(script, cut) : script, seconds));
                assertThat(catchThrowable(() -> cutting.create(cut))).as("step 2d: the cut-off walk is refused")
                    .hasMessageContaining("volume_project_failed");
            }
            String text = byHelper ? "helper" : "controller";
            String stamped = projectOf(cut);
            long counted = inodesOf(stamped);
            assertThat(List.of(stamped.isEmpty() || "0".equals(stamped), counted < 1L + 10 + CUT_FILES,
                    recordOf(cut)))
                .as("step 2d (" + text + "): THE ASSERTION, cut midway (" + counted + " of " + (1 + 10 + CUT_FILES)
                    + " counted) and no record")
                .containsExactly(false, true, "");
            if (byHelper) {
                assertThat(shell.run(helper + HostShell.quote(cut)).ok()).as("step 2d: the helper again").isTrue();
            } else {
                xfs.create(cut);
            }
            assertThat(List.of(projectOf(cut), inodesOf(stamped), recordOf(cut).equals(stamped + " " + inodeOf(cut))))
                .as("step 2d (" + text + "): the next create walked it whole and recorded it")
                .containsExactly(stamped, 1L + 10 + CUT_FILES, true);
        }

        // 2e. A removed folder takes its record with it, by both texts.
        xfs.destroy(root + "/9/data");
        shell.run("bash " + HostShell.quote(base + "/helper") + " volume-destroy "
            + HostShell.quote(root + "/11/data"));
        assertThat(List.of(shell.run("test -e " + HostShell.quote(XfsVolumeOperations.walkedRecordOf(root
                + "/9/data"))).ok(), shell.run("test -e " + HostShell.quote(XfsVolumeOperations.walkedRecordOf(root
                + "/11/data"))).ok()))
            .as("step 2e: no record outlives its folder").containsExactly(false, false);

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

    /** The files each adopted folder of step 2b holds, in ten folders. */
    private static final int FILES = 5000;

    /** The files each folder of step 2d holds, enough that a walk is still going when it is killed. */
    private static final int CUT_FILES = 8000;

    /** What {@link #timed} prints after a script: the milliseconds it took on the host. */
    private static final String TOOK = "xf1-took-ms=";

    /** Runs the script on the host and adds the milliseconds it took there, without the ssh round trip, to took. */
    private static HostShell.@NonNull Result timed(@NonNull String script, long seconds, @NonNull List<Long> took) {
        HostShell.Result result = shell.run("s=$(date +%s%N); ( " + script + " ); r=$?; echo " + TOOK
            + "$(( ($(date +%s%N) - s) / 1000000 )); exit $r", seconds);
        Matcher at = Pattern.compile(TOOK + "(\\d+)").matcher(result.text());
        if (at.find()) {
            took.add(Long.parseLong(at.group(1)));
        }
        return result;
    }

    /** @return whether the helper's own volume-create of the folder succeeded, its time on the host added to took */
    private static boolean helped(@NonNull String helper, @NonNull String folder, @NonNull List<Long> took) {
        return timed(helper + HostShell.quote(folder), HostShell.PAYLOAD_TIMEOUT_SECONDS, took).ok();
    }

    /** Makes the folder holding {@code count} empty files in ten folders, before it has any project (adopted). */
    private static void fill(@NonNull String folder, int count) {
        HostShell.Result made = shell.run("f=" + HostShell.quote(folder) + "; mkdir -p \"$f\" && for d in 0 1 2 3 4 5 6"
            + " 7 8 9; do mkdir \"$f/$d\" && (cd \"$f/$d\" && seq " + (count / 10) + " | xargs touch) || exit 1; done");
        assertThat(made.ok()).as("the folder filled: " + made.text()).isTrue();
    }

    /**
     * The script started in a session of its own and killed, whole, the moment the folder's top has a project: a walk
     * cut off as a timeout cuts it. Always fails.
     */
    private static @NonNull String cutOff(@NonNull String script, @NonNull String folder) {
        return "setsid sh -c " + HostShell.quote(script) + " </dev/null >/dev/null 2>&1 & p=$!; while kill -0 \"$p\""
            + " 2>/dev/null; do i=$(xfs_io -c lsproj " + HostShell.quote(folder) + " 2>/dev/null | sed -n"
            + " 's/^projid = //p'); if [ -n \"$i\" ] && [ \"$i\" != 0 ]; then kill -KILL -- -\"$p\"; break; fi; done;"
            + " wait \"$p\"; exit 1";
    }

    /** @return the entries the root's quota report counts under the project id, 0 for none */
    private static long inodesOf(@NonNull String id) {
        String count = shell.run("xfs_quota -x -c 'report -p -i -N -n' " + HostShell.quote(root) + " | awk -v p="
            + HostShell.quote("#" + id) + " '$1 == p { print $2 }'").text().trim();
        return count.isEmpty() ? 0 : Long.parseLong(count);
    }

    /** @return the folder's walk record as it holds it, empty for none */
    private static @NonNull String recordOf(@NonNull String folder) {
        return shell.run("cat " + HostShell.quote(XfsVolumeOperations.walkedRecordOf(folder)) + " 2>/dev/null || true")
            .text().trim();
    }

    private static @NonNull String inodeOf(@NonNull String path) {
        return shell.run("stat -c %i " + HostShell.quote(path)).text().trim();
    }

    private static @NonNull String changeTimeOf(@NonNull String path) {
        return shell.run("stat -c %z " + HostShell.quote(path)).text().trim();
    }
}
