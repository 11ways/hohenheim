package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.server.util.PosixPaths;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Locale;

/**
 * The btrfs member's operations: one subvolume per volume, a qgroup limit per subvolume,
 * read-only snapshots beside it.
 *
 * AIDEV-NOTE: every command is idempotent BY CONSTRUCTION rather than by probing first --
 * a create over an existing subvolume, a destroy of an absent one and a quota re-apply all
 * succeed. A probe-then-act pair over a host shell is two round trips with a race between
 * them, and the loser of that race is a deploy that refuses over a directory that exists.
 *
 * AIDEV-NOTE: {@code btrfs quota enable} is run before every limit. It is a no-op on a
 * filesystem that already has quotas on, and without it {@code qgroup limit} fails on a
 * freshly carved filesystem -- the first workspace on a new host is exactly the case
 * nobody would have tested by hand.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class BtrfsVolumeOperations extends ShellVolumeOperations {

    /** Where a snapshot of {@code <root>/<id>/<name>} lands: {@code <root>/.snapshots/...}. */
    public static final String SNAPSHOT_DIRECTORY = ".snapshots";

    public BtrfsVolumeOperations(@NonNull HostShell shell) {
        super(shell);
    }

    @Override
    protected @NonNull VolumeBackend backend() {
        return VolumeBackend.BTRFS;
    }

    @Override
    public boolean create(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        // A plain directory left by an earlier backend is NOT silently adopted: it would
        // take no quota and no snapshot, which is the failure this whole tier exists to
        // make impossible. Only an absent path or an existing subvolume is acceptable.
        return runCreate("[ -e " + quoted + " ]", privileged(PrivilegedHelper.Verb.VOLUME_CREATE,
            this.sudo + "mkdir -p " + HostShell.quote(PosixPaths.parentOf(hostPath))
                + " && { " + this.sudo + "btrfs subvolume show " + quoted + " >/dev/null 2>&1"
                + " || " + this.sudo + "btrfs subvolume create " + quoted + "; }", hostPath), hostPath);
    }

    /**
     * AIDEV-NOTE: the limit is given to the subvolume's quota group by its id on the volume root, never by the
     * subvolume's path: btrfs opens a transaction charged to the subvolume a path names, so on a folder over its limit
     * every change of it failed with "Disk quota exceeded", raising and removing it included (R10 N2). The id form
     * works on such a folder. The helper's {@code volume-quota} verb runs the same commands.
     */
    @Override
    public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
        String quoted = HostShell.quote(hostPath);
        String root = HostShell.quote(mountpointOf(hostPath));
        String limit = bytes == null || bytes <= 0 ? "none" : String.valueOf(bytes);
        run(privileged(PrivilegedHelper.Verb.VOLUME_QUOTA,
            this.sudo + "btrfs quota enable " + root + " >/dev/null 2>&1;"
                + " " + this.sudo + "btrfs subvolume show " + quoted + " >/dev/null"
                + " && qgroup=$(" + this.sudo + "btrfs inspect-internal rootid " + quoted + ")"
                + " && " + this.sudo + "btrfs qgroup limit " + limit + " \"0/$qgroup\" " + root, hostPath, limit),
            "volume_quota_failed", hostPath);
    }

    /**
     * AIDEV-NOTE: the no-copy-on-write attribute ({@code chattr +C}) on the subvolume's own directory, which every
     * file made in it inherits. The mark is read first: a directory that carries it is left as it is, an empty one is
     * marked, and one that holds files without it is refused, since btrfs leaves files already there copy-on-write. A
     * snapshot still works: each block is copied once, the first time it changes after one.
     */
    @Override
    public void overwriteInPlace(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_IN_PLACE,
            "if " + this.sudo + "lsattr -d " + quoted + " | cut -d' ' -f1 | grep -q C; then :; elif [ -n \"$("
                + this.sudo + "ls -A " + quoted + ")\" ]; then echo " + HostShell.quote(hostPath
                + " already holds files") + " >&2; false; else " + this.sudo + "chattr +C " + quoted + "; fi",
            hostPath), "volume_in_place_failed", hostPath);
    }

    @Override
    public long usage(@NonNull String hostPath) {
        HostShell.Result result = this.shell.run(privileged(PrivilegedHelper.Verb.VOLUME_USAGE,
            this.sudo + "btrfs qgroup show --raw -f " + HostShell.quote(hostPath), hostPath));
        if (!result.ok()) {
            Blast.log("VOLUMES: btrfs could not report usage of", hostPath, "-", result.text());
            return -1;
        }
        return referencedBytes(result.text());
    }

    /**
     * Measures the folder, its filesystem's accounting switched on first where it is off: the helper's quota verb
     * switches it on and gives the folder the limit it holds already, so nothing of its limit changes.
     *
     * AIDEV-NOTE: btrfs counts a filesystem's existing files by a rescan the kernel starts when accounting is switched
     * on; until it ends, qgroup show says its numbers may be wrong, which {@link #referencedBytes} reads as unknown, so
     * a folder measured during it is never judged on a partial count (R12 B2).
     */
    @Override
    public long measure(@NonNull String hostPath, @Nullable Long heldLimit) {
        long used = usage(hostPath);
        if (used >= 0) {
            return used;
        }
        try {
            setQuota(hostPath, heldLimit);
        } catch (Violations unswitched) {
            // A host that refused to switch accounting on leaves the use unknown, said in words by the caller.
            Blast.log("VOLUMES: btrfs accounting could not be switched on for", hostPath, "-",
                unswitched.getMessage());
            return -1;
        }
        return usage(hostPath);
    }

    /**
     * Parse the referenced-bytes column out of {@code btrfs qgroup show --raw -f}.
     *
     * AIDEV-NOTE: package-visible so the unit test reads the SAME parser the host lane
     * does. The header lines vary between btrfs-progs releases, so the parser keys on the
     * first line whose first field looks like a qgroup id, never on a line number. A rescan still running, or
     * accounting the filesystem itself calls inconsistent, makes the count unknown: btrfs prints its numbers
     * anyway, short of what the folder holds.
     */
    static long referencedBytes(@NonNull String output) {
        String lower = output.toLowerCase(Locale.ROOT);
        if (lower.contains("rescan is running") || lower.contains("qgroup data inconsistent")) {
            return -1;
        }
        for (String line : output.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length >= 2 && fields[0].matches("\\d+/\\d+")) {
                try {
                    return Long.parseLong(fields[1]);
                } catch (NumberFormatException notANumber) {
                    return -1;
                }
            }
        }
        return -1;
    }

    @Override
    public @NonNull String snapshot(@NonNull String hostPath, @NonNull String label) {
        String target = snapshotPathFor(hostPath, label);
        run(privileged(PrivilegedHelper.Verb.VOLUME_SNAPSHOT,
            this.sudo + "mkdir -p " + HostShell.quote(PosixPaths.parentOf(target))
                + " && " + this.sudo + "btrfs subvolume snapshot -r " + HostShell.quote(hostPath) + " "
                + HostShell.quote(target), hostPath, target),
            "volume_snapshot_failed", hostPath);
        return target;
    }

    @Override
    public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
        String volume = HostShell.quote(hostPath);
        String snapshot = HostShell.quote(snapshotPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_REVERT,
            "{ " + this.sudo + "btrfs subvolume show " + snapshot + " >/dev/null 2>&1 || { echo "
                + HostShell.quote(snapshotPath + " is gone") + " >&2; false; }; } && { if " + this.sudo
                + "btrfs subvolume show " + volume + " >/dev/null 2>&1; then " + this.sudo + "btrfs subvolume delete "
                + volume + "; else " + this.sudo + "rm -rf " + volume + "; fi; } && " + this.sudo
                + "btrfs subvolume snapshot " + snapshot + " " + volume, hostPath, snapshotPath),
            "volume_revert_failed", hostPath);
    }

    /**
     * Destroys a snapshot, then its instance's folder of the snapshot tree once that holds nothing: a backup's
     * snapshot is its folder's only content, so its delete otherwise left an empty {@code .snapshots/<id>} behind.
     */
    @Override
    public void deleteSnapshot(@NonNull String snapshotPath) {
        destroy(snapshotPath);
        String mirror = PosixPaths.parentOf(snapshotPath);
        String tree = PosixPaths.parentOf(mirror);
        if (SNAPSHOT_DIRECTORY.equals(PosixPaths.nameOf(tree))) {
            pruneOwner(PosixPaths.parentOf(tree) + "/" + PosixPaths.nameOf(mirror));
        }
    }

    @Override
    public void destroy(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_DESTROY,
            "if " + this.sudo + "btrfs subvolume show " + quoted + " >/dev/null 2>&1; then"
                + " " + this.sudo + "btrfs subvolume delete " + quoted + "; else " + this.sudo + "rm -rf "
                + quoted + "; fi",
            hostPath),
            "volume_destroy_failed", hostPath);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        String mirror = PosixPaths.parentOf(ownerPath) + "/" + SNAPSHOT_DIRECTORY + "/" + PosixPaths.nameOf(ownerPath);
        run(privileged(PrivilegedHelper.Verb.VOLUME_PRUNE, removedWhenEmpty(ownerPath) + " && "
                + removedWhenEmpty(mirror), ownerPath),
            "volume_destroy_failed", ownerPath);
    }

    /** {@code rmdir} of a real directory that holds nothing; an absent one, a symlink or a full one is left alone. */
    private @NonNull String removedWhenEmpty(@NonNull String path) {
        String quoted = HostShell.quote(path);
        return "if [ -d " + quoted + " ] && [ ! -L " + quoted + " ]; then " + this.sudo
            + "rmdir --ignore-fail-on-non-empty " + quoted + "; fi";
    }

    /**
     * Where a snapshot of this volume lands: a sibling {@code .snapshots} tree that mirrors
     * the volume's own {@code <instance>/<name>} layout, so a snapshot is never inside the
     * volume it copies (which would make the next snapshot recursive).
     */
    public static @NonNull String snapshotPathFor(@NonNull String hostPath,
                                                  @NonNull String label) {
        String parent = PosixPaths.parentOf(hostPath);
        String name = PosixPaths.nameOf(hostPath);
        String stamp = Now.instant().toString().replace(':', '-').replace('.', '-');
        return PosixPaths.parentOf(parent) + "/" + SNAPSHOT_DIRECTORY + "/"
            + PosixPaths.nameOf(parent) + "/" + name + "@"
            + sanitize(label) + "-" + stamp;
    }

    /** The btrfs filesystem a path lives on; the whole volume root is one filesystem. */
    private static @NonNull String mountpointOf(@NonNull String hostPath) {
        return PosixPaths.parentOf(PosixPaths.parentOf(hostPath));
    }

    private static @NonNull String sanitize(@NonNull String label) {
        String cleaned = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-");
        return cleaned.isBlank() ? "snapshot" : cleaned;
    }

}
