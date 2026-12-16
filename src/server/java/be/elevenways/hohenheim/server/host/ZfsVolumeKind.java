package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * ZFS: a dataset per folder, {@code refquota}, native read-only snapshots. ZFS copies every write: no dataset property
 * turns that off, so a folder overwritten in place is refused here, never silently written copy-on-write. A dataset
 * goes back only by {@code zfs rollback -r}, which destroys every later snapshot of it, and is replaced only by
 * {@code zfs destroy -r}, which destroys all of them: no folder of it is put back or replaced in place.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ZfsVolumeKind implements VolumeBackendKind {

    public static final Identifier ID = HohenheimIds.id("zfs");

    @Override public @NonNull Identifier typeId() { return ID; }
    @Override public @NonNull String getDisplayName() { return "ZFS"; }
    @Override public @NonNull String icon() { return "database"; }
    @Override public @NonNull BadgeColor color() { return BadgeVariant.SUCCESS; }
    @Override public boolean isImplemented() { return true; }
    @Override public boolean filesystemEnforcesQuota() { return true; }
    @Override public boolean supportsSnapshot() { return true; }
    @Override public boolean supportsOverwriteInPlace() { return false; }
    @Override public boolean putsBackKeepingSnapshots() { return false; }
    @Override public boolean fastSynchronousWrites() { return false; }
    @Override public boolean installerArea() { return true; }
    @Override public @NonNull String filesystem() { return "zfs"; }

    @Override
    public @NonNull VolumeOperations operations(@NonNull HostShell shell, int helperMinimum) {
        return new ZfsVolumeOperations(this, shell, helperMinimum);
    }

    @Override
    public @NonNull List<ServerProgram> programs() {
        return List.of(ServerPrograms.ZFS, ServerPrograms.ZPOOL);
    }
}
