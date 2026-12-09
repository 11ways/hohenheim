package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.server.host.QuotaCount;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static be.elevenways.hohenheim.server.runtime.IncusDefinitions.ROOT_DEVICE;

/**
 * THE gate in front of THE write of an existing workload's root size: every size written on a system container's root
 * on a btrfs pool of Incus (a save, a stopped container's deploy, the repair of a limit the pool lost, the undo of a
 * save that failed) is judged first against what that root REFERENCES, read on the pool in one call with the state of
 * the pool's count, and so is a backup about to be put back on it ({@link #holds}); a root that is no quota group (a
 * virtual machine's, a container's on another pool or on one the daemon does not list) is only grown, and only while
 * stopped, as before.
 *
 * AIDEV-NOTE: THE ONE HARD RULE of the root disk (review of 2026-12-08): no write may leave a btrfs container root with
 * a limit below what the root references where the pool can say so, as a root at its limit fails its writes and a
 * lower one wedges the guest (measured by G1 on daystrom). So the edit is private to this class and only
 * {@link #change} and {@link #grow} reach it, the first through {@link #judge}: a size below the referenced bytes is
 * never written, a lowering and a first size keep {@link #roomBytes} above them, a raise needs no room, and a lowering
 * whose read-back finds the guest wrote past the new limit meanwhile is put back. No guest is ever stopped, restarted
 * or refused its start here.
 *
 * AIDEV-NOTE: THE ONE RULE where the pool cannot be read (helper older than 30, counting, inconsistent, quotas off, a
 * pool the daemon does not list, a failed read; fourth review of 2026-12-08), decided in {@link #withoutPool} alone:
 * only a LOWERING needs the pool ({@link Purpose#lowers}: a save's or an undo's to a smaller size, a restore under a
 * size smaller than the backup's) and is refused without it. Everything origin 930161f5d did (a raise, a first size,
 * a repair, a raise-back, a restore of a backup that carries no size) proceeds unjudged as origin did, and the result
 * says in one sentence that the pool could not be read so the limit was not verified ({@link #unverified}).
 *
 * AIDEV-NOTE: the read, the write and its read-back run under ONE deadline the caller makes as its host work starts:
 * every daemon request is capped at what is LEFT of it as it is sent ({@link IncusClient#until}), so a conditional
 * write's read, its retries and the wait for its operation share it, and every pool read is given the whole seconds
 * left, rounded down, none started with less than one (read as unreadable then); an undo gets one further deadline of
 * {@link #BOUND}. The true worst case of a save holding its transaction is so twice the bound (40 s), plus the
 * scheduling of the last call's end; RootDiskSizeTest step 10 asserts it, and step 10b that one slow call leaves the
 * next only what is left.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusRootLimit {

    /** The longest one change of a root's size takes, its read, write and read-back together; an undo gets one more. */
    static final Duration BOUND = RootDiskSizeSupport.SAVE_BOUND;

    /** Why a root size is written or judged: what the gate asks of it. */
    enum Purpose {

        /** An operator's save: a lowering and a first size keep room above what the root references. */
        SAVE,

        /**
         * A stopped container's deploy whose stored size is above what Incus holds, or Incus holds none: judged as a
         * raise or a first size is; a deploy never lowers a root.
         */
        DEPLOY,

        /** The size Incus already holds written again where the pool lost its limit: never below what it references. */
        REPAIR,

        /** What Incus held before a save's write was put back, no size at all included. */
        UNDO,

        /**
         * A backup about to replace the root's content, judged against the size the root keeps afterwards as a first
         * size is, with room to spare: nothing is written for it.
         */
        RESTORE;

        /**
         * @param current the size Incus holds now, null for none
         * @return whether {@code size} keeps room above what the root references
         */
        boolean keepsRoom(@Nullable Integer current, int size) {
            return switch (this) {
                case SAVE -> current == null || size < current;
                case DEPLOY -> current == null;
                case RESTORE -> true;
                case REPAIR, UNDO -> false;
            };
        }

        /**
         * @param current the size Incus holds now, for a restore the size the backup was taken with; null for none
         * @return whether {@code size} lowers the root, which alone needs a pool that can be read
         */
        boolean lowers(@Nullable Integer current, int size) {
            return switch (this) {
                case SAVE, DEPLOY, UNDO, RESTORE -> current != null && size < current;
                case REPAIR -> false;
            };
        }

        /** @return whether the size may be taken off the root, which only an undo of a first size does */
        boolean mayClear() {
            return switch (this) {
                case UNDO -> true;
                case SAVE, DEPLOY, REPAIR, RESTORE -> false;
            };
        }
    }

    /** What the root's pool lets the gate read of it. */
    enum Kind {

        /** A system container's root on a pool the daemon lists as btrfs: a quota group the pool counts. */
        QUOTA_GROUP,

        /** A virtual machine's root, or a container's on a pool the daemon lists with another driver: only grown. */
        GROWN,

        /** A container's root on a pool the daemon does not list, whose driver cannot be told: grown as before. */
        UNLISTED
    }

    /**
     * What a change did.
     *
     * @param written whether Incus took the size (a refusal before the write says false)
     * @param refused why the size does not hold now, in words, null when it holds on the pool
     * @param undo    how a save that holds puts back what Incus held before, should its row not be written
     */
    record Change(boolean written, @Nullable Microcopy refused, RootDiskSizeSupport.@NonNull Undo undo) {

        Change(boolean written, @Nullable Microcopy refused) {
            this(written, refused, RootDiskSizeSupport.Undo.NOTHING);
        }
    }

    /**
     * What putting back the size Incus held before a save's write did.
     *
     * @param unchanged whether Incus held that size already, so nothing was written
     * @param failed    why it could not be put back, in words, null once it was
     * @param holds     the size Incus holds, as last read
     * @param read      whether {@code holds} was read
     * @param left      whether Incus held a size the put back may not start from, so it was left as it was
     */
    private record PutBack(boolean unchanged, @Nullable Microcopy failed, @Nullable Integer holds, boolean read,
                           boolean left) {
    }

    private final @NonNull IncusDeviceLane lane;
    private final @NonNull IncusClient incus;
    private final @NonNull IncusRootDiskCount count;
    private final @NonNull InstanceSpec spec;
    private final @NonNull String pool;
    private final @NonNull Kind kind;
    private final @NonNull Duration bound;
    private final @NonNull Consumer<Microcopy> told;

    /**
     * @param kind  what the root's pool lets the gate read of it
     * @param bound {@link #BOUND} outside a test
     * @param told  where a repair, and a limit given without the pool's word, is said
     */
    IncusRootLimit(@NonNull IncusDeviceLane lane, @NonNull IncusClient incus, @NonNull IncusRootDiskCount count,
                   @NonNull InstanceSpec spec, @NonNull String pool, @NonNull Kind kind, @NonNull Duration bound,
                   @NonNull Consumer<Microcopy> told) {
        this.lane = lane;
        this.incus = incus;
        this.count = count;
        this.spec = spec;
        this.pool = pool;
        this.kind = kind;
        this.bound = bound;
        this.told = told;
    }

    /** @return the least room a lowered or first-sized root keeps above what it references */
    static long roomBytes(long referencedBytes) {
        return Math.max(ByteUnit.GIGABYTE.bytes(1) / 2, referencedBytes / 10);
    }

    /**
     * @param room whether the size keeps {@link #roomBytes} above what the root references
     * @return the smallest whole GiB a root referencing {@code referencedBytes} may be given
     */
    static int smallestGb(long referencedBytes, boolean room) {
        long need = referencedBytes + (room ? roomBytes(referencedBytes) : 0);
        long gib = ByteUnit.GIGABYTE.bytes(1);
        return (int) Math.max(1, (need + gib - 1) / gib);
    }

    /**
     * Gives the quota-group root {@code target}, judged on the pool's read first, read back on the pool after; a pool
     * that lost the limit while Incus keeps the size is repaired, judged too. A save whose size Incus took and the
     * pool does not hold is put back to what Incus held before, judged too. A save on a root that is no quota group
     * writes nothing, as before: its stopped deploy grows it ({@link #grow}), and a lowering there is refused.
     *
     * AIDEV-NOTE: an interrupt is passed on as it comes, also one between the write and its read-back (third review
     * of 2026-12-08), with no remote call tried on the interrupted thread: Incus may then hold the new size while the
     * save rolls back. It does not stay silent: the next deploy compares the two and says the size Incus holds and the
     * record's (IncusDeviceLane.reconcileRootDisk: kept, or raised again while stopped), and the app's disk gauge
     * shows the limit Incus holds as last observed (ObserveInstanceDisk), beside the record's size in its settings.
     *
     * AIDEV-NOTE: once a write may have been asked, any failure is put back before the change ends, a RuntimeException
     * of a client (HostTrustException, say) included, which ends it as a refusal in words, so a save never rolls back
     * its row over a size Incus took (second review of 2026-12-08).
     *
     * @param kept   the size the app's record keeps when a save is refused, for the words of an undo that failed
     * @param within the deadline of this change, made as the caller's host work began
     * @return what was done; a refusal before anything was written says why in words
     * @throws InterruptedIOException when the wait is interrupted
     */
    @NonNull Change change(@NonNull Purpose purpose, int target, @Nullable Integer kept, Now.@NonNull Deadline within)
            throws InterruptedIOException {
        if (purpose == Purpose.UNDO || purpose == Purpose.RESTORE
                || (this.kind != Kind.QUOTA_GROUP && purpose != Purpose.SAVE)) {
            throw new IllegalStateException("a change is a save, or judged on a quota group's root; an undo only after"
                + " one");
        }
        Integer current;
        try {
            current = IncusDeviceLane.rootSizeOf(client(within).instance(this.spec.handle()));
        } catch (IOException unanswered) {
            rethrowIfInterrupted(unanswered);
            return new Change(false, failed(within, unanswered));
        }
        if (this.kind != Kind.QUOTA_GROUP) {
            return new Change(false, withoutPool(purpose, current, target, unreadable(null)));
        }
        QuotaCount.RootRead before = read(this.spec.handle(), within);
        Microcopy unheld;
        try {
            if (!Objects.equals(current, target)) {
                Microcopy refused = write(purpose, current, target, before, within);
                if (refused != null) {
                    return new Change(false, refused);
                }
            }
            unheld = readBack(purpose, current, target, within);
        } catch (IOException | RuntimeException taken) {
            if (taken instanceof IOException io) {
                rethrowIfInterrupted(io);
            }
            unheld = failed(within, taken);
        }
        if (unheld == null) {
            return purpose == Purpose.SAVE ? new Change(true, null, () -> this.undoSave(current, target, kept))
                : new Change(true, null);
        }
        return afterWrite(purpose, current, target, kept, unheld);
    }

    /**
     * Judges content landed as the container {@code landed} on this root's pool against {@code size}, the size the root
     * keeps once it holds that content, as a first size is judged; nothing is written. A pool that cannot be read
     * refuses only where {@code size} is smaller than {@code taken} ({@link #withoutPool}).
     *
     * @param taken  the size the content was taken under, null for none
     * @param within the deadline of the judgement
     * @return why the size would not hold it, in words naming both figures and the smallest that would; null when it
     *         would or cannot be told
     */
    @Nullable Microcopy holds(@NonNull String landed, int size, @Nullable Integer taken,
                              Now.@NonNull Deadline within) {
        QuotaCount.RootRead read = this.kind == Kind.QUOTA_GROUP ? read(landed, within) : null;
        Microcopy cannot = unreadable(read);
        if (cannot == null) {
            return judge(Purpose.RESTORE, taken, size, Objects.requireNonNull(read));
        }
        Microcopy refused = withoutPool(Purpose.RESTORE, taken, size, cannot);
        if (refused == null) {
            unverified(true, size, cannot);
        }
        return refused;
    }

    /**
     * Reads back on the pool that it holds {@code target}, repairing a limit the pool lost while Incus kept the size.
     *
     * @param current the size Incus held before the write, null for none
     * @return why the pool does not hold it, null when it does or cannot say and the size proceeds unverified
     * @throws IOException when the daemon refuses or does not answer within the deadline
     */
    private @Nullable Microcopy readBack(@NonNull Purpose purpose, @Nullable Integer current, int target,
                                         Now.@NonNull Deadline within) throws IOException {
        QuotaCount.RootRead after = read(this.spec.handle(), within);
        Microcopy unheld = unheld(purpose, current, target, after, within);
        if (unheld == null || !lost(after)) {
            return unheld;
        }
        // A size written again where Incus already holds it changes nothing on the pool (measured on daystrom
        // 2026-12-08): another size first, then the wanted one, each judged; and none at all where the wanted one
        // would be below what the root references now, a limit lost having hidden its growth.
        Microcopy refused = judge(Purpose.REPAIR, target, target, after);
        if (refused == null) {
            refused = write(Purpose.REPAIR, target, target + 1, after, within);
        }
        if (refused == null) {
            // The second write is judged on what the pool says now, never on the read before the first.
            refused = write(Purpose.REPAIR, target + 1, target, read(this.spec.handle(), within), within);
        }
        if (refused != null) {
            return refused;
        }
        QuotaCount.RootRead repaired = read(this.spec.handle(), within);
        unheld = unheld(Purpose.REPAIR, target, target, repaired, within);
        if (unheld == null && unreadable(repaired) == null) {
            this.told.accept(HohenheimMicrocopy.INSTANCE.of("root_disk_limit_repaired")
                .withArg("pool", this.pool).withArg("size", ByteUnit.GIGABYTE.bytes(target))
                .withArg("said", after.said()));
        }
        return unheld;
    }

    /**
     * Grows a root that is no quota group, only while its workload is stopped and never smaller, as before; one on a
     * pool the daemon does not list is said to be unverified.
     *
     * @throws IOException when the workload runs, the size would shrink it, or the daemon refuses
     */
    void grow(int target, @NonNull ContainerState state) throws IOException {
        if (this.kind == Kind.QUOTA_GROUP) {
            throw new IllegalStateException("a quota group's root is changed through the judged change, never grown");
        }
        if (state != ContainerState.STOPPED) {
            // The load-bearing guard, not a convenience: a running VM's grow is ACCEPTED and
            // not performed, and the accepted config then blocks the correct retry.
            throw new IOException("REFUSED to resize the root disk of '" + this.spec.handle()
                + "': the workload is " + state + " and a root disk can only be resized"
                + " while it is STOPPED, but for a container on a btrfs pool. Stop it and deploy again.");
        }
        Integer current = IncusDeviceLane.rootSizeOf(this.incus.instance(this.spec.handle()));
        if (current != null && target < current) {
            throw new IOException("REFUSED to shrink the root disk of '" + this.spec.handle()
                + "' from " + current + "GiB to " + target + "GiB: a root disk can only"
                + " grow. Create a smaller workload and migrate the data instead.");
        }
        edit(this.incus, target);
        if (this.kind == Kind.UNLISTED) {
            unverified(false, target, unreadable(null));
        }
    }

    /**
     * After a write that did not end held: a save puts back what Incus held before, judged as an undo, under one
     * further deadline; a deploy keeps what was written and says it. Either says what Incus holds where that is
     * another size than the record's (a repair whose second write failed leaves the size one above it).
     */
    private @NonNull Change afterWrite(@NonNull Purpose purpose, @Nullable Integer previous, int target,
                                       @Nullable Integer kept, @NonNull Microcopy reason)
            throws InterruptedIOException {
        if (purpose != Purpose.SAVE) {
            Integer holds;
            try {
                holds = IncusDeviceLane.rootSizeOf(client(Now.deadline(this.bound)).instance(this.spec.handle()));
            } catch (IOException | RuntimeException unread) {
                if (unread instanceof IOException io) {
                    rethrowIfInterrupted(io);
                }
                return new Change(true, reason);
            }
            return new Change(true, Objects.equals(holds, target) ? reason
                : HohenheimMicrocopy.VIOLATIONS.of("root_disk_holds_other").withArg("reason", reason)
                .withArg("incus", RootDiskSizeSupport.sizeOf(holds, true))
                .withArg("record", RootDiskSizeSupport.sizeOf(target, true)));
        }
        PutBack back = this.putBackTo(previous, holds -> true);
        if (back.failed() != null) {
            return new Change(true, undoFailed(reason, back.failed(), back.holds(), back.read(), kept));
        }
        // Incus holding what it held before, a save of what it held already changed nothing to put back.
        return new Change(false, back.unchanged() && Objects.equals(previous, target) ? reason
            : putBack(reason, previous));
    }

    /**
     * Puts back what Incus held before a save whose size held, after its row was not written: the save's change is
     * undone through the gate as any undo is, but only from the size this save wrote.
     *
     * AIDEV-NOTE: Incus holding another size than this save wrote means another writer changed it since (a direct
     * model save, a deploy): putting {@code previous} back would undo THEIR change, so Incus is left as it is and the
     * log says so (review of F2, 2026-12-09); the instance resource's own saves of one app go one at a time
     * (RootDiskChanges' per-app lock), so this is never another save through it.
     *
     * @param wrote the size this save wrote
     * @param kept  the size the app's record keeps
     * @return null once Incus holds {@code previous} again or was left as another writer left it, else why not and
     *         what Incus and the record now hold, and that saving the size again applies it
     */
    private @Nullable Microcopy undoSave(@Nullable Integer previous, int wrote, @Nullable Integer kept)
            throws InterruptedIOException {
        PutBack back = this.putBackTo(previous, holds -> Objects.equals(holds, wrote));
        if (back.left()) {
            Blast.log("INCUS ROOT DISK:", this.spec.handle(), "- not put back to",
                HohenheimViolations.textOf(RootDiskSizeSupport.sizeOf(previous, true)), "after its save failed: Incus"
                + " holds", HohenheimViolations.textOf(RootDiskSizeSupport.sizeOf(back.holds(), true)), "instead of",
                HohenheimViolations.textOf(RootDiskSizeSupport.sizeOf(wrote, true)), "this save wrote, so another"
                + " change is left as it is");
            return null;
        }
        if (back.failed() == null) {
            return null;
        }
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_not_put_back").withArg("failed", back.failed())
            .withArg("incus", RootDiskSizeSupport.sizeOf(back.holds(), back.read()))
            .withArg("record", RootDiskSizeSupport.sizeOf(kept, true));
    }

    /**
     * Writes {@code previous} back on the root, judged as an undo, under one further deadline of the bound.
     *
     * @param from whether the size Incus holds now may be put back from; one it may not is left as it is
     */
    private @NonNull PutBack putBackTo(@Nullable Integer previous, @NonNull Predicate<@Nullable Integer> from)
            throws InterruptedIOException {
        Now.Deadline again = Now.deadline(this.bound);
        Integer holds = null;
        boolean read = false;
        try {
            holds = IncusDeviceLane.rootSizeOf(client(again).instance(this.spec.handle()));
            read = true;
            if (Objects.equals(holds, previous)) {
                return new PutBack(true, null, holds, true, false);
            }
            if (!from.test(holds)) {
                return new PutBack(false, null, holds, true, true);
            }
            return new PutBack(false, write(Purpose.UNDO, holds, previous, read(this.spec.handle(), again), again),
                holds, true, false);
        } catch (IOException | RuntimeException undone) {
            if (undone instanceof IOException io) {
                rethrowIfInterrupted(io);
            }
            Microcopy failed = failed(again, undone);
            if (read) {
                try {
                    holds = IncusDeviceLane.rootSizeOf(client(again).instance(this.spec.handle()));
                } catch (IOException | RuntimeException unread) {
                    if (unread instanceof IOException io) {
                        rethrowIfInterrupted(io);
                    }
                    return new PutBack(false, failed, null, false, false);
                }
            }
            return new PutBack(false, failed, holds, read, false);
        }
    }

    /**
     * THE write of a root's size, behind its judgement: nothing is written that {@link #judge} refuses.
     *
     * @return why it was not written, null once Incus holds it
     * @throws IOException when the daemon refuses or does not answer within the bound
     */
    private @Nullable Microcopy write(@NonNull Purpose purpose, @Nullable Integer current, @Nullable Integer size,
                                      QuotaCount.@NonNull RootRead read, Now.@NonNull Deadline within)
            throws IOException {
        Microcopy refused = judge(purpose, current, size, read);
        if (refused != null) {
            return refused;
        }
        edit(client(within), size);
        return null;
    }

    /** Writes the root size alone, the rest of its device kept (its boot priority above the media's), read back. */
    private void edit(@NonNull IncusClient client, @Nullable Integer size) throws IOException {
        Map<String, Object> fresh = this.lane.rootDevice(this.spec, this.pool, size);
        client.editInstance(this.spec.handle(), (config, devices) -> {
            Map<String, Object> root = new LinkedHashMap<>();
            if (devices.get(ROOT_DEVICE) instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> root.put(String.valueOf(key), value));
            }
            root.putAll(fresh);
            if (size == null) {
                root.remove("size");
            }
            IncusDeviceLane.applyBus(root, IncusDeviceLane.diskBus(this.spec.guestDrivers()));
            devices.put(ROOT_DEVICE, root);
        });
        Integer actual = IncusDeviceLane.rootSizeOf(client.instance(this.spec.handle()));
        if (!Objects.equals(actual, size)) {
            throw new IOException("Resize of the root disk of '" + this.spec.handle() + "' to "
                + (size == null ? "no size" : size + "GiB") + " did not take: the daemon reports "
                + (actual == null ? "no size" : actual + "GiB"));
        }
    }

    /**
     * THE judgement of a root size before it is written, on what the pool said in one read.
     *
     * @param current the size Incus holds now, null for none
     * @return why {@code size} may not be written now, null when it may
     */
    private @Nullable Microcopy judge(@NonNull Purpose purpose, @Nullable Integer current, @Nullable Integer size,
                                      QuotaCount.@NonNull RootRead read) {
        if (size == null) {
            if (!purpose.mayClear()) {
                throw new IllegalArgumentException("only an undo takes a root's size off");
            }
            return null;
        }
        Microcopy cannot = unreadable(read);
        if (cannot != null) {
            return withoutPool(purpose, current, size, cannot);
        }
        long referenced = Objects.requireNonNull(Objects.requireNonNull(read.root()).referencedBytes());
        boolean room = purpose.keepsRoom(current, size);
        int smallest = smallestGb(referenced, room);
        if (size >= smallest) {
            return null;
        }
        return switch (purpose) {
            case REPAIR -> HohenheimMicrocopy.VIOLATIONS.of("root_disk_lost_below_use").withArg("pool", this.pool)
                .withArg("used", referenced).withArg("size", ByteUnit.GIGABYTE.bytes(size))
                .withArg("smallest", ByteUnit.GIGABYTE.bytes(smallest));
            case RESTORE -> HohenheimMicrocopy.VIOLATIONS.of("root_disk_restore_below").withArg("used", referenced)
                .withArg("size", ByteUnit.GIGABYTE.bytes(size)).withArg("smallest", ByteUnit.GIGABYTE.bytes(smallest));
            case SAVE, DEPLOY, UNDO -> HohenheimMicrocopy.VIOLATIONS.of("root_disk_below_use")
                .withArg("used", referenced).withArg("smallest", ByteUnit.GIGABYTE.bytes(smallest));
        };
    }

    /**
     * THE one rule where the pool cannot say what the root holds (fourth review of 2026-12-08): a lowering needs the
     * pool and is refused without it; anything else proceeds unjudged, as origin 930161f5d wrote it.
     *
     * @param current the size Incus holds now, for a restore the size the backup was taken with; null for none
     * @param cannot  why the pool cannot say, in words
     * @return {@code cannot} for a lowering, null for anything else
     */
    private static @Nullable Microcopy withoutPool(@NonNull Purpose purpose, @Nullable Integer current, int size,
                                                   @NonNull Microcopy cannot) {
        return purpose.lowers(current, size) ? cannot : null;
    }

    /**
     * @param read what the pool said, null for a root that is no quota group, whose pool is never read
     * @return why the pool cannot say what the root references, in words; null when it said it on a settled count
     */
    private @Nullable Microcopy unreadable(QuotaCount.@Nullable RootRead read) {
        return switch (this.kind) {
            case GROWN -> HohenheimMicrocopy.VIOLATIONS.of("root_disk_lower_pool").withArg("pool", this.pool);
            case UNLISTED -> HohenheimMicrocopy.VIOLATIONS.of("root_disk_pool_unknown").withArg("pool", this.pool);
            case QUOTA_GROUP -> {
                QuotaCount.RootRead asked = Objects.requireNonNull(read, "a quota group's root is read");
                QuotaCount.Root root = asked.root();
                if (root == null) {
                    yield this.count.unread(this.pool, asked);
                }
                if (root.state().standing() != QuotaCount.Standing.COUNTED) {
                    yield this.count.notCounted(this.pool, root.state());
                }
                yield root.referencedBytes() != null ? null : this.count.unread(this.pool,
                    new QuotaCount.RootRead(null, QuotaCount.Cause.COUNT, asked.said()));
            }
        };
    }

    /** Says that a size, or what was put back under one, was not verified on a pool that could not be read. */
    private void unverified(boolean restore, int size, @NonNull Microcopy cannot) {
        if (this.kind == Kind.GROWN) {
            // A pool of another driver is never read, as on origin: there is nothing it failed to say.
            return;
        }
        Blast.log("INCUS ROOT DISK:", this.spec.handle(), "- not verified on the pool", this.pool, "-",
            HohenheimViolations.textOf(cannot));
        this.told.accept(HohenheimMicrocopy.INSTANCE.of("root_disk_unread_unverified")
            .withArg("what", restore ? "restore" : "size").withArg("pool", this.pool)
            .withArg("size", ByteUnit.GIGABYTE.bytes(size)));
    }

    /**
     * @param current the size Incus held before the write, null for none
     * @return why the pool does not hold {@code target} as it read, null when it does, or when it cannot say and the
     *         size proceeds unverified ({@link #withoutPool}), said
     */
    private @Nullable Microcopy unheld(@NonNull Purpose purpose, @Nullable Integer current, int target,
                                       QuotaCount.@NonNull RootRead read, Now.@NonNull Deadline within) {
        if (within.passed()) {
            return tooSlow();
        }
        Microcopy cannot = unreadable(read);
        if (cannot != null) {
            Microcopy refused = withoutPool(purpose, current, target, cannot);
            if (refused == null) {
                unverified(false, target, cannot);
            }
            return refused;
        }
        QuotaCount.Root root = Objects.requireNonNull(read.root());
        Long wanted = ByteUnit.GIGABYTE.bytes(target);
        if (!wanted.equals(root.limitBytes())) {
            return HohenheimMicrocopy.VIOLATIONS.of("root_disk_limit_not_held").withArg("pool", this.pool)
                .withArg("size", wanted).withArg("said", read.said());
        }
        // The guest may write between the judging read and the write: a root that references more than the limit it
        // now holds is wedged, so a save puts the previous size back (afterWrite), naming both figures.
        long referenced = Objects.requireNonNull(root.referencedBytes());
        return referenced <= wanted ? null : HohenheimMicrocopy.VIOLATIONS.of("root_disk_grew_past")
            .withArg("used", referenced).withArg("size", wanted);
    }

    /** @return whether the pool, counted, holds no limit at all on the root: a quota toggle lost it */
    private static boolean lost(QuotaCount.@NonNull RootRead read) {
        QuotaCount.Root root = read.root();
        return root != null && root.state().standing() == QuotaCount.Standing.COUNTED
            && root.referencedBytes() != null && root.limitBytes() == null;
    }

    /**
     * Passes on an interrupt, and only an interrupt ({@link RootDiskSizeSupport#interrupted}): a call that ran out of
     * its time is no interrupt.
     *
     * @throws InterruptedIOException when {@code failure} is an interrupt
     */
    static void rethrowIfInterrupted(@NonNull IOException failure) throws InterruptedIOException {
        if (RootDiskSizeSupport.interrupted(failure)) {
            throw (InterruptedIOException) failure;
        }
    }

    /**
     * @return what the pool says of the container {@code handle}'s root on this pool and of its count; with less than
     *         a second of {@code within} left (the shell counts whole seconds) it is not asked and reads as unread
     */
    private QuotaCount.@NonNull RootRead read(@NonNull String handle, Now.@NonNull Deadline within) {
        if (within.remainingMillis() < 1000) {
            return new QuotaCount.RootRead(null, QuotaCount.Cause.COUNT,
                "less than a second of the bound was left to read the pool");
        }
        return this.count.root(handle, this.pool, within.remaining());
    }

    /** @return a client of the daemon whose every request waits at most what is left of {@code within} */
    private @NonNull IncusClient client(Now.@NonNull Deadline within) {
        return this.incus.until(within);
    }

    /** @return the words of a daemon that failed, or of the bound that ran out */
    private @NonNull Microcopy failed(Now.@NonNull Deadline within, @NonNull Exception failure) {
        // Every call is capped at what is left of the bound, so a socket that timed out ran the bound out.
        return within.passed() || failure instanceof SocketTimeoutException ? tooSlow()
            : HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
            .withArg("said", HohenheimViolations.reasonOf(failure));
    }

    private @NonNull Microcopy tooSlow() {
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_too_slow").withArg("bound", this.bound);
    }

    private static @NonNull Microcopy putBack(@NonNull Microcopy reason, @Nullable Integer previous) {
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_put_back").withArg("reason", reason)
            .withArg("previous", RootDiskSizeSupport.sizeOf(previous, true));
    }

    private static @NonNull Microcopy undoFailed(@NonNull Microcopy reason, @NonNull Microcopy failed,
                                                 @Nullable Integer holds, boolean read, @Nullable Integer kept) {
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_undo_failed").withArg("reason", reason)
            .withArg("failed", failed).withArg("incus", RootDiskSizeSupport.sizeOf(holds, read))
            .withArg("record", RootDiskSizeSupport.sizeOf(kept, true));
    }
}
