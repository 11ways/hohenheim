package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * XFS mounted with project quota: a plain folder with a project id of its own, a hard block limit on that project, its
 * use read off the quota (no disk walk). Writes go straight to their blocks, so a database's synchronous writes run at
 * the disk's speed (measured 02-12: as fast as ext4, 2.4 times btrfs) and its files are overwritten in place without
 * any mark. It takes no instant snapshot: a folder is held still by a consistent copy (a reflink where the filesystem
 * has them) while its owner is stopped, and such copies are independent, so one put back keeps every other.
 *
 * AIDEV-NOTE: ext4 project quotas are NOT registered as a kind of this code: the same {@code xfs_quota} commands reach
 * ext4 only in foreign mode ({@code -f}), whose project subcommand depends on the xfsprogs release, and ext4 needs the
 * {@code project} feature set when it was made; no lane of this build proves that, so it would be a quota nothing
 * proved enforcing (S1, 2026-12-02).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class XfsProjectQuotaKind implements VolumeBackendKind {

    public static final Identifier ID = HohenheimIds.id("xfs_prjquota");

    /** This kind's branches of the volume verbs make a folder since {@link PrivilegedHelper#XFS_SINCE}. */
    @Override public int helperSince() { return PrivilegedHelper.XFS_SINCE; }

    @Override public @NonNull Identifier typeId() { return ID; }
    @Override public @NonNull String getDisplayName() { return "XFS project quota"; }
    @Override public @NonNull String icon() { return "hard-drive"; }
    @Override public @NonNull BadgeColor color() { return BadgeVariant.SUCCESS; }
    @Override public boolean isImplemented() { return true; }
    @Override public boolean filesystemEnforcesQuota() { return true; }
    @Override public boolean supportsSnapshot() { return false; }
    @Override public boolean supportsOverwriteInPlace() { return true; }
    @Override public boolean putsBackKeepingSnapshots() { return true; }
    @Override public boolean fastSynchronousWrites() { return true; }
    @Override public boolean installerArea() { return true; }
    @Override public @NonNull String filesystem() { return "xfs"; }
    @Override public @NonNull List<String> mountOptions() { return List.of("prjquota", "pquota"); }

    @Override
    public @NonNull VolumeOperations operations(@NonNull HostShell shell, int helperMinimum) {
        return new XfsVolumeOperations(this, shell, Math.max(this.helperSince(), helperMinimum));
    }

    @Override
    public @NonNull List<ServerProgram> programs() {
        return List.of(ServerPrograms.XFS_QUOTA, ServerPrograms.XFS_IO);
    }
}
