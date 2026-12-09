package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;

/**
 * Capability: a per-workload ROOT disk quota the daemon really enforces -- the
 * declared-capability shape of {@link DeviceAttachSupport}, for the one device a
 * workload cannot detach. A runtime without it must refuse a spec that declares
 * {@code rootDiskGb} BY NAME; it must never accept the number and ignore it.
 *
 * AIDEV-NOTE: the root disk is deliberately NOT an {@code instance_devices} row. It has
 * no attach/detach lifecycle, it cannot be moved between workloads, and it is created by
 * the image rather than by us -- modelling it as a device would give it the wrong quota
 * release, the wrong reconcile and a detach that cannot exist. It is a SETTING with its
 * own charge (InstanceRootDiskQuota) into the SAME disk-GB bucket, so an owner's disk cap
 * covers what they actually occupy.
 */
public interface RootDiskSizeSupport {

    /**
     * The size in GB the DAEMON reports for the workload's root device, or null when it
     * declares none (inheriting the profile/image default).
     *
     * AIDEV-NOTE: this reads the daemon's DECLARED value, which on Incus 7.3 is not the
     * same fact as the volume's real size -- see {@link #changeRootDisk} for the
     * measurement. Never quote it as proof a resize landed while the workload ran.
     */
    @Nullable Integer rootDiskGb(@NonNull InstanceSpec spec) throws IOException;

    /**
     * The longest a saved root size's change on the daemon takes, its read, write and read-back together: a resource
     * save does it before its write transaction opens, a direct model save inside it ({@link #changeRootDisk}).
     */
    Duration SAVE_BOUND = Duration.ofSeconds(20);

    /**
     * Brings a root size an operator just saved to an existing workload: where it is a limit on its pool, written and
     * verified in the save in every state, or refused with the root as it was; what waits for the next deploy (a VM,
     * a root on another pool) is judged now where it can be. This and the deploy are the only ways a size reaches an
     * existing workload.
     *
     * MEASURED on Incus 7.3 + btrfs (daystrom, 2026-08-07): growing a RUNNING VM's root
     * device returns success and updates the daemon's config while the backing volume
     * and the guest's block device stay at the old size -- and because Incus then keys
     * the work off that config value, the correct retry to the same size while stopped
     * is silently skipped, so the lie is permanent. So a VM's size waits for its stopped
     * deploy. A system container's root on a btrfs pool is a quota group limit, which
     * moves at once while it runs, raised or lowered (daystrom, 2026-12-08), and is never
     * given less than it references; its limit is then read on the pool, never trusted
     * from the daemon's echo of its own config.
     *
     * @param keptGb the size the record keeps should the save be refused, null for none
     * @param bound  the longest the change may take; an undo of a change that failed takes one more
     * @return how to put back what the daemon held before, for a save whose row is then not written
     * @throws be.elevenways.zenit.common.validation.Violations the refusal, the root as it was or what it holds said
     * @throws IOException when the daemon cannot be asked; an {@link #interrupted} one only for a real interrupt
     */
    @NonNull Undo changeRootDisk(@NonNull InstanceSpec spec, int sizeGb, @Nullable Integer keptGb,
                                 @NonNull Duration bound) throws IOException;

    /**
     * Puts back what the daemon held before a {@link #changeRootDisk} whose save then wrote no row, through the same
     * gate as an undo (a lowering back needs a pool that can be read), within one further bound, and only from the
     * size that save wrote: a daemon holding another size is left as it is, logged.
     */
    @FunctionalInterface
    interface Undo {

        /** A change that wrote nothing: nothing to put back. */
        Undo NOTHING = () -> null;

        /**
         * @return null once the daemon holds what it held before, or was left holding another writer's size; else
         *         words saying why not, what the daemon and the record now hold, and that saving the size again
         *         applies it
         * @throws InterruptedIOException when the thread is interrupted
         */
        @Nullable Microcopy undo() throws InterruptedIOException;
    }

    /**
     * @return whether {@code failure} is an interrupt of the thread, which a caller passes on with the thread's flag
     *         restored, never words: a call that ran out of its time is none
     *
     * AIDEV-NOTE: SocketTimeoutException IS an InterruptedIOException, so a bare catch of the latter rethrew every
     * daemon that did not answer within the bound out of the change and past its undo (found by RootDiskSizeTest
     * step 10, 2026-12-08).
     */
    static boolean interrupted(@NonNull IOException failure) {
        return failure instanceof InterruptedIOException && !(failure instanceof SocketTimeoutException);
    }

    /** @return a root's size in words: a size, none, or what could not be read */
    static @NonNull Microcopy sizeOf(@Nullable Integer sizeGb, boolean read) {
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of("root_disk_size_of")
            .withArg("set", !read ? "unknown" : sizeGb == null ? "no" : "yes");
        return sizeGb == null ? words : words.withArg("size", ByteUnit.GIGABYTE.bytes(sizeGb));
    }
}
