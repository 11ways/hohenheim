package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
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
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class XfsVolumeOperations extends ShellVolumeOperations {

    /** Every project id this kind hands out is above this one. */
    static final int FIRST_PROJECT_ID = 99999;

    /** What the usage script prints before the quota report: the folder's project id. */
    static final String PROJECT_LINE = "projid=";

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

    /** Gives the folder the project id in {@code $id}, or the next free one when that is empty or 0. */
    private @NonNull String assignProject(@NonNull String quotedPath, @NonNull String quotedRoot) {
        return "exec 9>" + quotedRoot + "/.hohenheim-projects.lock && flock 9 && "
            + "if [ -z \"$id\" ] || [ \"$id\" = 0 ]; then id=$({ " + this.sudo + "xfs_quota -x -c 'report -p -n -N' "
            + quotedRoot + " 2>/dev/null | awk '{sub(/^#/, \"\", $1); print $1}'; for f in " + quotedRoot
            + "/*/*; do [ -d \"$f\" ] && " + this.sudo + "xfs_io -c lsproj \"$f\" 2>/dev/null"
            + " | sed -n 's/^projid = \\([0-9]*\\)$/\\1/p'; done; } | awk 'BEGIN { m = " + FIRST_PROJECT_ID + " }"
            + " $1 ~ /^[0-9]+$/ && $1 + 0 > m { m = $1 + 0 } END { print m + 1 }'); fi && "
            + this.sudo + "xfs_quota -x -c \"project -s -p " + "$(cd " + quotedPath + " && pwd -P) $id\" "
            + quotedRoot + " >/dev/null";
    }

    @Override
    public boolean create(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        String root = HostShell.quote(rootOf(hostPath));
        return runCreate("[ -e " + quoted + " ]", privileged(PrivilegedHelper.Verb.VOLUME_CREATE,
            this.sudo + "mkdir -p " + quoted + " && " + projectOf(quoted) + assignProject(quoted, root), hostPath),
            hostPath);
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
            "volume_snapshot_failed", hostPath);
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
     * The folder made again as the copy holds it, keeping its project id (its limit and its report stay its own).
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
        String sudo = this.sudo;
        run(privileged(PrivilegedHelper.Verb.VOLUME_REVERT,
            "{ [ -d " + copy + " ] || { echo " + HostShell.quote(snapshotPath + " is gone") + " >&2; false; }; } && "
                + "{ [ ! -e " + old + " ] || { [ ! -e " + volume + " ] && " + sudo + "mv " + old + " " + volume
                + "; } || { echo " + HostShell.quote(hostPath + " has an earlier put-back's old folder beside it;"
                + " nothing was changed") + " >&2; false; }; } && { " + projectOf(volume) + "} && "
                + sudo + "rm -rf " + work + " && { " + sudo + "cp -a --reflink=auto " + copy + " " + work + " || { "
                + sudo + "rm -rf " + work + "; false; }; } && { [ ! -e " + volume + " ] || " + sudo + "mv " + volume
                + " " + old + " || { " + sudo + "rm -rf " + work + "; false; }; } && { " + sudo + "mv " + work + " "
                + volume + " || { [ ! -e " + old + " ] || " + sudo + "mv " + old + " " + volume + "; " + sudo
                + "rm -rf " + work + "; false; }; } && " + assignProject(volume, HostShell.quote(rootOf(hostPath)))
                + " && { " + sudo + "rm -rf " + old + " || true; }",
                hostPath, snapshotPath),
            "volume_revert_failed", hostPath);
    }

    /** Removes the folder (a copy in the snapshot tree too), and takes its project's limit away. */
    @Override
    public void destroy(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_DESTROY,
            "if [ -e " + quoted + " ] || [ -L " + quoted + " ]; then " + projectOf(quoted) + this.sudo + "rm -rf "
                + quoted + " && if [ -n \"$id\" ] && [ \"$id\" != 0 ]; then " + this.sudo
                + "xfs_quota -x -c \"limit -p bhard=0 $id\" " + HostShell.quote(rootOf(hostPath))
                + " >/dev/null; fi; fi", hostPath),
            "volume_destroy_failed", hostPath);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        pruneTree(ownerPath);
    }
}
