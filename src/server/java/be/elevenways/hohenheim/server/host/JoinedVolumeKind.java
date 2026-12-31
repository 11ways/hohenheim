package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The join of a pool of drives as they are (mergerfs): shared folders only, each a plain folder over the drives'
 * own files, with no size limit, no snapshot and no count of what it holds.
 *
 * AIDEV-NOTE: recognised by the mount's type {@code fuse.mergerfs}, which findmnt names and {@code stat -f} does not
 * (it says {@code fuse}, D1 E1). What a folder here holds is "not known": a walk of tens of terabytes is no reading.
 * Its folders are never deleted by Hohenheim (the helper's volume-destroy refuses on a join): they hold the files
 * the drives came with.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class JoinedVolumeKind implements VolumeBackendKind {

    public static final Identifier ID = HohenheimIds.id("joined_drives");

    /** What the join keeps free on every drive before it takes a new file ({@code minfreespace} of its mount). */
    public static final long KEPT_FREE_BYTES = 15L * 1024 * 1024 * 1024;

    @Override public @NonNull Identifier typeId() { return ID; }
    @Override public @NonNull String getDisplayName() { return "Drives as they are"; }
    @Override public @NonNull String icon() { return "hard-drive"; }
    @Override public @NonNull BadgeColor color() { return BadgeVariant.WARNING; }
    @Override public boolean isImplemented() { return true; }
    @Override public boolean filesystemEnforcesQuota() { return false; }
    @Override public boolean supportsSnapshot() { return false; }
    @Override public boolean supportsOverwriteInPlace() { return false; }
    @Override public boolean putsBackKeepingSnapshots() { return false; }
    @Override public boolean fastSynchronousWrites() { return false; }
    @Override public boolean sharedFoldersOnly() { return true; }
    @Override public boolean keepsFoldersOnOneDrive() { return true; }
    @Override public boolean adoptsFiles() { return true; }
    @Override public boolean installerArea() { return false; }
    @Override public @NonNull String filesystem() { return "fuse.mergerfs"; }

    /** Its folders are made and shared through the helper's join branches since {@link PrivilegedHelper#VERSION} 33. */
    @Override public int helperSince() { return PrivilegedHelper.INNER_GROUPS_SINCE; }

    @Override
    public @NonNull VolumeOperations operations(@NonNull HostShell shell, int helperMinimum) {
        return new JoinedVolumeOperations(this, shell, Math.max(this.helperSince(), helperMinimum));
    }

    @Override
    public @NonNull List<ServerProgram> programs() {
        return List.of(ServerPrograms.MERGERFS);
    }
}
