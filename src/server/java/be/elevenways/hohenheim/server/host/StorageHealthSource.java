package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * One kind of storage whose health a host is read for (ZFS pools, btrfs filesystems, md arrays, SMART drives),
 * registered in {@link StorageHealthSources}: a new kind is one registered member, read in the same one round trip.
 *
 * AIDEV-NOTE: a source whose kernel side is absent (no ZFS module, no md driver, no btrfs mounted) answers with no
 * devices; one whose kernel side is there and whose tool is not installed did NOT answer ({@link Answer#unread}): only
 * an answer can make a device vanish, so a tool uninstalled never reads as every pool exported.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface StorageHealthSource {

    /**
     * What a source's lines printed, judged: the devices it answered with, possibly none, or why it could not be read.
     *
     * @param devices every device it answered with, null when it could not be read
     * @param reason  why it could not be read, null when it answered
     * @param tool    the tool a {@link StorageDevice.NotKnown#TOOL_MISSING} reason names
     */
    record Answer(@Nullable List<StorageDevice> devices, StorageDevice.@Nullable NotKnown reason,
                  @Nullable String tool) {

        /** @return the answer of a source that listed {@code devices} */
        public static @NonNull Answer of(@NonNull List<StorageDevice> devices) {
            return new Answer(List.copyOf(devices), null, null);
        }

        /** @return the answer of a source that could not be read, and why */
        public static @NonNull Answer unread(StorageDevice.@NonNull NotKnown reason, @Nullable String tool) {
            return new Answer(null, reason, tool);
        }

        /** @return whether the source answered with its list */
        public boolean answered() {
            return this.devices != null;
        }
    }

    /** @return the id its devices are stored under */
    @NonNull Identifier id();

    /** @return what one of its devices is called, before the device's own name: "ZFS pool" */
    @NonNull Microcopy label();

    /**
     * @param shell the host's shell, which says whether the lines run as root
     * @return the POSIX shell lines printing what {@link #answer} reads; their stderr is read with their stdout
     */
    @NonNull String lines(@NonNull HostShell shell);

    /**
     * @param outOfUse the serials of the drives an operator took out of use, which the lines must never ask
     * @return {@link #lines(HostShell)}, for a source that asks no drive by itself
     */
    default @NonNull String lines(@NonNull HostShell shell, @NonNull List<String> outOfUse) {
        return this.lines(shell);
    }

    /**
     * @param status the exit status of its lines
     * @return what its lines printed, judged
     */
    @NonNull Answer answer(@NonNull String output, int status);

    /** @return the event a device of it raises when it enters a state worse than healthy */
    @NonNull NotificationEvents troubled();

    /** @return the event a device of it raises when it is healthy again after one */
    @NonNull NotificationEvents recovered();

    /** @return the event a device of it raises when the source answers without it */
    @NonNull NotificationEvents vanished();

    /**
     * @return the state the source as a whole is judged in when it does not answer in time while it had devices (a
     *         suspended ZFS pool hangs {@code zpool status} itself), null for one whose silence judges nothing
     */
    @Nullable StorageHealth whenSilent();

    /**
     * @param now    a device this source judged now
     * @param before what was stored of it before, null for a device never read
     * @return the device as what it was before changes its judgement (an NVMe drive whose media errors grew); the
     *         device itself for a source whose judgement needs no history
     */
    default @NonNull StorageDevice since(@NonNull StorageDevice now, @Nullable StorageDevice before) {
        return now;
    }

    /**
     * @return whether a device leaving trouble now is a recovery to announce: false when it is judged by another rule
     *         than the trouble was, so the trouble was never the device's (an NVMe drive once judged by smartctl's
     *         overall word)
     */
    default boolean recovers(@NonNull StorageDevice now, @Nullable StorageDevice before) {
        return true;
    }
}
