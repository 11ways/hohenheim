package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Btrfs: a subvolume per folder, a qgroup limit, read-only snapshots; a folder may be overwritten in place
 * (nodatacow), and one put back from a snapshot is a new subvolume beside the others, so every other snapshot stays.
 * Every write of a folder without the in-place mark goes through its copy-on-write tree, so its synchronous writes are
 * not fast.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class BtrfsVolumeKind implements VolumeBackendKind {

    public static final Identifier ID = HohenheimIds.id("btrfs");

    @Override public @NonNull Identifier typeId() { return ID; }
    @Override public @NonNull String getDisplayName() { return "Btrfs"; }
    @Override public @NonNull String icon() { return "layer-group"; }
    @Override public @NonNull BadgeColor color() { return BadgeVariant.SUCCESS; }
    @Override public boolean isImplemented() { return true; }
    @Override public boolean filesystemEnforcesQuota() { return true; }
    @Override public boolean supportsSnapshot() { return true; }
    @Override public boolean supportsOverwriteInPlace() { return true; }
    @Override public boolean putsBackKeepingSnapshots() { return true; }
    @Override public boolean fastSynchronousWrites() { return false; }
    @Override public boolean installerArea() { return true; }
    @Override public @NonNull String filesystem() { return "btrfs"; }

    @Override
    public @NonNull VolumeOperations operations(@NonNull HostShell shell, int helperMinimum) {
        return new BtrfsVolumeOperations(this, shell, helperMinimum);
    }

    /**
     * A btrfs root's quota accounting is read off sysfs, which needs no root: its qgroups folder exists exactly while
     * accounting is on (R12 B2: a fresh root had it off, and a size limit then went unjudged), and its
     * {@code inconsistent} file says 1 while the count is not kept, when no limit holds, and 0 while it is (daystrom
     * 2026-12-08); a file that is missing or says anything else is {@code unknown}, never read as kept.
     */
    @Override
    public @NonNull String probeLines() {
        return "u=$(findmnt -no UUID --target \"$p\" || true); "
            + "if [ -n \"$u\" ] && [ -d \"/sys/fs/btrfs/$u\" ]; then if [ -d \"/sys/fs/btrfs/$u/qgroups\" ]; then"
            + " case \"$(cat \"/sys/fs/btrfs/$u/qgroups/inconsistent\" 2>/dev/null || true)\" in"
            + " 0) echo " + ACCOUNTING_LINE + "on ;; 1) echo " + ACCOUNTING_LINE + "uncounted ;;"
            + " *) echo " + ACCOUNTING_LINE + "unknown ;; esac;"
            + " else echo " + ACCOUNTING_LINE + "off; fi; fi";
    }

    @Override
    public @Nullable String accountingCommand(@NonNull String root) {
        return "sudo btrfs quota enable " + HostShell.quote(root);
    }

    @Override
    public @Nullable String recountCommand(@NonNull String root) {
        return "sudo " + QuotaCount.command(HostShell.quote(root));
    }

    @Override
    public @NonNull List<ServerProgram> programs() {
        return List.of(ServerPrograms.BTRFS, ServerPrograms.CHATTR, ServerPrograms.LSATTR);
    }
}
