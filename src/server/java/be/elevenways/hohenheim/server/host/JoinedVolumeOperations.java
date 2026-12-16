package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A shared folder on the join of a pool of drives as they are: a plain folder made, grouped and shared through the
 * helper; no size limit, snapshot, copy in place or removal.
 *
 * AIDEV-NOTE: every refusal here is said, never done another way: the folder's files are the drives' own, so a
 * removal would delete what its owner brought (the helper refuses one on a join too), and a usage is "not known"
 * rather than a walk of every file.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedVolumeOperations extends ShellVolumeOperations {

    JoinedVolumeOperations(@NonNull VolumeBackend kind, @NonNull HostShell shell, int helperMinimum) {
        super(kind, shell, helperMinimum);
    }

    /** A kind that came after the helper: a server without one refuses it in words. */
    @Override
    protected boolean legacyGranted() {
        return false;
    }

    @Override
    public boolean create(@NonNull String hostPath) {
        String quoted = HostShell.quote(hostPath);
        return runCreate("[ -d " + quoted + " ]", privileged(PrivilegedHelper.Verb.VOLUME_CREATE,
            this.sudo + "mkdir -p " + quoted, hostPath), hostPath);
    }

    /** No limit is kept on a join: none asked is no change; one asked is refused in words. */
    @Override
    public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
        if (bytes != null && bytes > 0) {
            throw refused(hostPath);
        }
    }

    @Override
    public void overwriteInPlace(@NonNull String hostPath) {
        throw refused(hostPath);
    }

    /** @return -1: what a folder over whole drives holds is not known without reading every file */
    @Override
    public long usage(@NonNull String hostPath) {
        return -1;
    }

    @Override
    protected @NonNull String snapshotAt(@NonNull String hostPath, @NonNull String target) {
        throw refused(hostPath);
    }

    @Override
    public void deleteSnapshot(@NonNull String snapshotPath) {
        throw refused(snapshotPath);
    }

    @Override
    public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
        throw refused(hostPath);
    }

    @Override
    public void destroy(@NonNull String hostPath) {
        throw refused(hostPath);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        throw refused(ownerPath);
    }

    /**
     * AIDEV-NOTE: mergerfs lets the kernel check access on its own inodes and hands it an entry's ACL only when it was
     * mounted with posix_acl=true (measured on daystrom 2026-12-16, mergerfs 2.42: without it a member of a group
     * named in the ACL is refused through the join and let in on the drive). A join keeps the options it was mounted
     * with, so this reads what the mount says now (its control file, readable by anyone), never the unit's text.
     */
    @Override
    public @Nullable Boolean takesGroupsByName(@NonNull String root) {
        HostShell.Result result = this.shell.run(ServerPrograms.GETFATTR.command() + " --only-values -n"
            + " user.mergerfs.posix_acl -- " + HostShell.quote(root + "/.mergerfs") + " 2>/dev/null", 30);
        String said = result.ok() ? result.text().trim() : "";
        return "true".equals(said) ? Boolean.TRUE : "false".equals(said) ? Boolean.FALSE : null;
    }

    private static @NonNull Violations refused(@NonNull String hostPath) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("volume_joined_refused").withArg("path", hostPath));
    }
}
