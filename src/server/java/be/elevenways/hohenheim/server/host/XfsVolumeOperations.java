package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The XFS project-quota kind's operations: a plain folder carrying a project id of its own, a hard block limit on that
 * project, its use read off the quota report, and consistent copies in the root's snapshot tree.
 *
 * AIDEV-NOTE: a folder's project id is read off the folder itself ({@code xfs_io -c lsproj}); a folder that has none is
 * given the next free id above every id the root's quota report or folders hold, under a lock on the root, so two
 * creates never share one. A folder put back from a copy keeps the id it had, so its limit and its report stay its own.
 * Ids start above {@value #FIRST_PROJECT_ID}, clear of the ids an operator's {@code /etc/projid} uses.
 *
 * AIDEV-NOTE: a copy ({@link #snapshot}) is only a point in time while nothing writes the folder: the kind declares no
 * snapshot, so a backup stops its owner for it and an app snapshot is refused (InstanceVolumes). {@code cp
 * --reflink=auto} makes it cost no room where the filesystem was made with reflink, which xfsprogs does by default.
 *
 * AIDEV-NOTE: the helper's XFS branches of the volume verbs run the same commands (tools/install-host.sh, helper
 * version {@link PrivilegedHelper#XFS_SINCE}); every verb here asks that version, so an older helper refuses in
 * words before anything runs. XfsVolumeLiveTest runs the helper's own text too: the controller's commands run in a
 * plain shell, the helper's under errexit with globbing off, and only the second failed (Merlina, 2026-12-04).
 *
 * AIDEV-NOTE: giving a folder its project ({@code xfs_quota project -s}) walks its whole tree, which a full folder on a
 * busy drive cannot finish in a probe's time (Gobelijn, 2026-12-18: a release failed on a 4.4 GB folder of small files
 * while backups wrote its drive). A folder whose walk FINISHED is not walked again: what is made in a folder carrying
 * the project-inherit flag gets its project by itself, and the kernel refuses a rename into it from another project.
 * That the walk finished is its own record beside the folder ({@link #walkedRecordOf}), never inferred from the
 * folder's id and flag, which a walk cut off leaves set on the top folder alone. The record names the project id and
 * the folder's inode, is removed before every walk and written only after one succeeded, and is removed before a
 * put-back brings content in from outside: a folder without a standing record is walked once more, never trusted.
 * A walk, a copy, a put-back and a remove do work that grows with the folder, so they run under the payload cap, not
 * the probe's. A helper older than {@link #WALKED_SINCE} walks at every create, as before.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class XfsVolumeOperations extends ShellVolumeOperations {

    /** Every project id this kind hands out is above this one. */
    static final int FIRST_PROJECT_ID = 99999;

    /** What the usage script prints before the quota report: the folder's project id. */
    static final String PROJECT_LINE = "projid=";

    /** What the elevated create's read prints when the folder's walk record stands, so no walk follows. */
    public static final String WALKED = "hohenheim-xfs-walked";

    /** The suffix of a folder's walk record, {@code .<folder><suffix>} beside it: the helper's {@code XFS_WALKED}. */
    public static final String WALKED_RECORD = ".xfs-walked";

    /** The helper version whose volume-create walks a folder only while its walk record does not stand. */
    public static final int WALKED_SINCE = 63;

    /** How long a script whose work grows with the folder (a walk, a copy, a put-back) may take. */
    private static final long FOLDER_WORK_SECONDS = HostShell.PAYLOAD_TIMEOUT_SECONDS;

    XfsVolumeOperations(@NonNull VolumeBackend kind, @NonNull HostShell shell, int helperMinimum) {
        super(kind, shell, helperMinimum);
    }

    /** A kind that came after the helper: a server without one refuses it in words, never through sudo by hand. */
    @Override
    protected boolean legacyGranted() {
        return false;
    }

    /** {@code id=<the folder's project id, empty for none>}, run without changing anything. */
    private @NonNull String projectOf(@NonNull String quotedPath) {
        return "id=$(" + this.sudo + "xfs_io -c lsproj " + quotedPath
            + " 2>/dev/null | sed -n 's/^projid = \\([0-9]*\\)$/\\1/p'); ";
    }

    /**
     * Where the record that a folder's walk finished lives: beside it, in its owner's folder, which no app sees and
     * which travels with it on the area.
     */
    public static @NonNull String walkedRecordOf(@NonNull String hostPath) {
        return PosixPaths.parentOf(hostPath) + "/." + PosixPaths.nameOf(hostPath) + WALKED_RECORD;
    }

    /** The shell test that the record holds the folder's project id in {@code $id} and its inode now. */
    private @NonNull String walked(@NonNull String quotedPath, @NonNull String quotedRecord) {
        return "[ -n \"$id\" ] && [ \"$id\" != 0 ] && [ -f " + quotedRecord + " ] && [ ! -L " + quotedRecord
            + " ] && [ \"$(" + this.sudo + "cat " + quotedRecord + " 2>/dev/null)\" = \"$id $(" + this.sudo
            + "stat -c %i " + quotedPath + ")\" ]";
    }

    /**
     * Gives the folder and everything in it the project id in {@code $id}, or the next free one when that is empty or
     * 0, then records that the walk finished; the record goes first, so a walk cut off leaves none.
     *
     * AIDEV-NOTE: the record is written by the shell's own redirect: this text runs only on a root shell, as a kind
     * that came after the helper never runs it elsewhere ({@link #legacyGranted}).
     */
    private @NonNull String assignProject(@NonNull String quotedPath, @NonNull String quotedRoot,
                                          @NonNull String quotedRecord) {
        return "exec 9>" + quotedRoot + "/.hohenheim-projects.lock && flock 9 && " + this.sudo + "rm -f "
            + quotedRecord + " && if [ -z \"$id\" ] || [ \"$id\" = 0 ]; then id=$({ " + this.sudo
            + "xfs_quota -x -c 'report -p -n -N' "
            + quotedRoot + " 2>/dev/null | awk '{sub(/^#/, \"\", $1); print $1}'; for f in " + quotedRoot
            + "/*/*; do [ -d \"$f\" ] && " + this.sudo + "xfs_io -c lsproj \"$f\" 2>/dev/null"
            + " | sed -n 's/^projid = \\([0-9]*\\)$/\\1/p'; done; } | awk 'BEGIN { m = " + FIRST_PROJECT_ID + " }"
            + " $1 ~ /^[0-9]+$/ && $1 + 0 > m { m = $1 + 0 } END { print m + 1 }'); fi && "
            + this.sudo + "xfs_quota -x -c \"project -s -p " + "$(cd " + quotedPath + " && pwd -P) $id\" "
            + quotedRoot + " >/dev/null && ino=$(" + this.sudo + "stat -c %i " + quotedPath + ") && printf '%s %s\\n'"
            + " \"$id\" \"$ino\" > " + quotedRecord;
    }

    /**
     * Makes the folder and walks it unless its walk record stands: on a root shell a read first and the walk only when
     * the record does not stand, on any other the helper's volume-create, which does both in its one call.
     *
     * @throws Violations {@code volume_project_failed} when the folder stands but its walk did not finish
     */
    @Override
    public boolean create(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        String record = HostShell.quote(walkedRecordOf(hostPath));
        String exists = "[ -e " + quoted + " ]";
        if (!this.shell.elevated()) {
            // A kind that came after the helper runs no legacy text on a shell that is not root (legacyGranted).
            HostShell.Result asked = createRun(exists, privileged(PrivilegedHelper.Verb.VOLUME_CREATE, "", hostPath),
                FOLDER_WORK_SECONDS);
            if (!asked.ok()) {
                throw failure(Boolean.TRUE.equals(present(hostPath)) ? "volume_project_failed"
                    : "volume_create_failed", hostPath, asked.text());
            }
            return !kept(asked);
        }
        HostShell.Result found = createRun(exists, "mkdir -p " + quoted + " && { " + projectOf(quoted) + "if "
            + walked(quoted, record) + "; then echo " + WALKED + "; fi; }", HostShell.TIMEOUT_SECONDS);
        if (!found.ok()) {
            throw failure("volume_create_failed", hostPath, found.text());
        }
        if (!found.text().contains(WALKED)) {
            run(projectOf(quoted) + assignProject(quoted, HostShell.quote(rootOf(hostPath)), record),
                "volume_project_failed", hostPath, FOLDER_WORK_SECONDS);
        }
        return !kept(found);
    }

    @Override
    public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
        String quoted = HostShell.quote(hostPath);
        String limit = bytes == null || bytes <= 0 ? "none" : String.valueOf(bytes);
        run(privileged(PrivilegedHelper.Verb.VOLUME_QUOTA, projectOf(quoted)
                + "[ -n \"$id\" ] && [ \"$id\" != 0 ] || { echo " + HostShell.quote(hostPath + " has no project id")
                + " >&2; false; }; " + this.sudo + "xfs_quota -x -c \"limit -p bhard="
                + (bytes == null || bytes <= 0 ? "0" : limit) + " $id\" " + HostShell.quote(rootOf(hostPath)),
                hostPath, limit),
            "volume_quota_failed", hostPath);
    }

    /** XFS never copies on write: every folder is overwritten in place, with no mark to set. */
    @Override
    public void overwriteInPlace(@NonNull String hostPath) {
    }

    @Override
    public long usage(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        HostShell.Result result = this.shell.run(privileged(PrivilegedHelper.Verb.VOLUME_USAGE, projectOf(quoted)
            + "echo " + PROJECT_LINE + "\"$id\"; " + this.sudo + "xfs_quota -x -c 'report -p -b -N -n' "
            + HostShell.quote(rootOf(hostPath)), hostPath));
        if (!result.ok()) {
            Blast.log("VOLUMES: xfs could not report usage of", hostPath, "-", result.text());
            return -1;
        }
        return usedBytes(result.text());
    }

    /**
     * Reads the folder's use out of what the usage script printed: its project id, then the root's report in 1 KiB
     * blocks ({@code #<id> <used> <soft> <hard> ...}).
     *
     * @return the bytes, -1 for a folder without a project id or one the report does not list
     */
    static long usedBytes(@NonNull String output) {
        String id = null;
        for (String line : output.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(PROJECT_LINE)) {
                id = trimmed.substring(PROJECT_LINE.length());
            }
        }
        if (id == null || id.isEmpty() || "0".equals(id)) {
            return -1;
        }
        for (String line : output.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 2 && fields[0].equals("#" + id)) {
                try {
                    return Math.multiplyExact(Long.parseLong(fields[1]), 1024L);
                } catch (NumberFormatException | ArithmeticException unreadable) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** A consistent copy only while nothing writes the folder; its owner holds still for it (see the class note). */
    @Override
    protected @NonNull String snapshotAt(@NonNull String hostPath, @NonNull String target) {
        run(privileged(PrivilegedHelper.Verb.VOLUME_SNAPSHOT,
            this.sudo + "mkdir -p " + HostShell.quote(PosixPaths.parentOf(target)) + " && [ ! -e "
                + HostShell.quote(target) + " ] && " + this.sudo + "cp -a --reflink=auto " + HostShell.quote(hostPath)
                + " " + HostShell.quote(target), hostPath, target),
            "volume_snapshot_failed", hostPath, FOLDER_WORK_SECONDS);
        return target;
    }

    @Override
    public void deleteSnapshot(@NonNull String snapshotPath) {
        destroy(snapshotPath);
        pruneMirrorOf(snapshotPath);
    }

    /** A copy on XFS is a plain folder ({@code cp -a}). */
    @Override
    protected @NonNull String copyMadeTest(@NonNull String quoted) {
        return "[ -d " + quoted + " ]";
    }

    /**
     * The folder made again as the copy holds it, keeping its project id (its limit and its report stay its own), and
     * walked: what the copy brought in carries no project, so its walk record goes before the copy does.
     *
     * AIDEV-NOTE: the copy is made beside the folder first and swapped in by two renames, so a copy that fails (room
     * short, an unreadable file) leaves the folder exactly as it was, never a partial one; the folder gets its project
     * back before the old one goes. An old folder an earlier put-back left beside a missing folder (a crash between
     * the renames) is put back first; one beside a folder is refused in words, never removed blindly.
     */
    @Override
    public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
        String volume = HostShell.quote(hostPath);
        String copy = HostShell.quote(snapshotPath);
        String parent = PosixPaths.parentOf(hostPath);
        String leaf = PosixPaths.nameOf(hostPath);
        String work = HostShell.quote(parent + "/." + leaf + ".revert");
        String old = HostShell.quote(parent + "/." + leaf + ".old");
        String record = HostShell.quote(walkedRecordOf(hostPath));
        String sudo = this.sudo;
        run(privileged(PrivilegedHelper.Verb.VOLUME_REVERT,
            "{ [ -d " + copy + " ] || { echo " + HostShell.quote(snapshotPath + " is gone") + " >&2; false; }; } && "
                + "{ [ ! -e " + old + " ] || { [ ! -e " + volume + " ] && " + sudo + "mv " + old + " " + volume
                + "; } || { echo " + HostShell.quote(hostPath + " has an earlier put-back's old folder beside it;"
                + " nothing was changed") + " >&2; false; }; } && { " + projectOf(volume) + "} && "
                + sudo + "rm -f " + record + " && "
                + sudo + "rm -rf " + work + " && { " + sudo + "cp -a --reflink=auto " + copy + " " + work + " || { "
                + sudo + "rm -rf " + work + "; false; }; } && { [ ! -e " + volume + " ] || " + sudo + "mv " + volume
                + " " + old + " || { " + sudo + "rm -rf " + work + "; false; }; } && { " + sudo + "mv " + work + " "
                + volume + " || { [ ! -e " + old + " ] || " + sudo + "mv " + old + " " + volume + "; " + sudo
                + "rm -rf " + work + "; false; }; } && "
                + assignProject(volume, HostShell.quote(rootOf(hostPath)), record)
                + " && { " + sudo + "rm -rf " + old + " || true; }",
                hostPath, snapshotPath),
            "volume_revert_failed", hostPath, FOLDER_WORK_SECONDS);
    }

    /** Removes the folder (a copy in the snapshot tree too) and its walk record, and takes its project's limit away. */
    @Override
    public void destroy(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_DESTROY,
            "if [ -e " + quoted + " ] || [ -L " + quoted + " ]; then " + projectOf(quoted) + this.sudo + "rm -rf "
                + quoted + " && if [ -n \"$id\" ] && [ \"$id\" != 0 ]; then " + this.sudo
                + "xfs_quota -x -c \"limit -p bhard=0 $id\" " + HostShell.quote(rootOf(hostPath))
                + " >/dev/null; fi; fi && " + this.sudo + "rm -f " + HostShell.quote(walkedRecordOf(hostPath)),
                hostPath),
            "volume_destroy_failed", hostPath, FOLDER_WORK_SECONDS);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        pruneTree(ownerPath);
    }
}
