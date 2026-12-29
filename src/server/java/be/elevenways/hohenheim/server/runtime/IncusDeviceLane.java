package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.hohenheim.server.instance.RootDisk;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationTold;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static be.elevenways.hohenheim.server.runtime.IncusDefinitions.ROOT_DEVICE;
import static be.elevenways.hohenheim.server.runtime.IncusDefinitions.USER_PREFIX;

/**
 * The volume and device lane of {@link IncusInstanceRuntime}: the root disk's size, extra
 * disks, NICs and install media, each written onto the instance and read back.
 *
 * AIDEV-NOTE: split out of IncusInstanceRuntime mechanically; the runtime still implements
 * {@link DeviceAttachSupport}, {@link RootDiskSizeSupport} and {@link RootDiskUsageSupport}
 * and delegates here, so callers probing for those capabilities see no change.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
final class IncusDeviceLane {

    /** Boot priority of the workload's own root disk while install media is attached. */
    static final String ROOT_BOOT_PRIORITY = "10";

    /** Boot priority of an attached install-media CD-ROM (below the root disk's). */
    static final String CDROM_BOOT_PRIORITY = "5";

    private final @NonNull IncusInstanceRuntime runtime;
    private final @NonNull IncusClient incus;
    private final @NonNull IncusNetworkPolicy policy;
    private final @NonNull Egress egress;
    private final @NonNull IncusWorkloadType type;

    IncusDeviceLane(@NonNull IncusInstanceRuntime runtime, @NonNull IncusClient incus,
                    @NonNull IncusNetworkPolicy policy, @NonNull Egress egress,
                    @NonNull IncusWorkloadType type) {
        this.runtime = runtime;
        this.incus = incus;
        this.policy = policy;
        this.egress = egress;
        this.type = type;
    }

    // -- the root disk ----------------------------------------------------------

    /** The disk device key naming the bus a virtual machine's disk is attached to. */
    static final String BUS_KEY = "io.bus";

    /**
     * @return the bus the guest's own disks (root and data) are attached to, null for the daemon's default
     *         (virtio-scsi), which every existing definition carries by leaving the key off
     */
    static @Nullable String diskBus(@NonNull GuestDrivers drivers) {
        return switch (drivers) {
            case VIRTIO -> null;
            case STANDARD -> "nvme";
        };
    }

    /**
     * @return the bus install media is attached to, null for the daemon's default (virtio-scsi): on standard
     *         hardware a USB optical drive, which every installer reads and the firmware boots
     */
    static @Nullable String mediaBus(@NonNull GuestDrivers drivers) {
        return switch (drivers) {
            case VIRTIO -> null;
            case STANDARD -> "usb";
        };
    }

    /** Write {@code bus} onto a disk device, or take the key away for the daemon's default. */
    static void applyBus(@NonNull Map<String, Object> device, @Nullable String bus) {
        if (bus == null) {
            device.remove(BUS_KEY);
        } else {
            device.put(BUS_KEY, bus);
        }
    }

    /**
     * The root disk device override: the guest's pool, its declared size when it declares one, and its disk bus.
     *
     * @param sizeGb null leaves the size to the image and the pool
     */
    @NonNull Map<String, Object> rootDevice(@NonNull InstanceSpec spec, @NonNull String pool,
                                            @Nullable Integer sizeGb) {
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "disk");
        device.put("path", "/");
        device.put("pool", pool);
        if (sizeGb != null) {
            device.put("size", sizeGb + "GiB");
        }
        applyBus(device, diskBus(spec.guestDrivers()));
        return device;
    }

    /** @return whether {@code spec}'s create body carries a root override: a size, a pool or a bus of its own */
    static boolean overridesRoot(@NonNull InstanceSpec spec) {
        return spec.rootDiskGb() != null || spec.storagePool() != null || diskBus(spec.guestDrivers()) != null;
    }

    /**
     * Bring the root disk's bus in {@code devices} to {@code spec}'s: an override that exists takes it or loses it,
     * and a guest needing a bus with no override yet gets the minimal one; a guest on the default without one stays
     * as it is.
     *
     * AIDEV-NOTE: the daemon refuses any change of the root device while the machine runs, so a changed bus reaches
     * a running machine only through the restart its kind declares for it (VmKind.restartBound); an unchanged one
     * writes the same device, which is no change.
     */
    void convergeRootBus(@NonNull InstanceSpec spec, @NonNull Map<String, Object> devices) throws IOException {
        String bus = diskBus(spec.guestDrivers());
        if (devices.get(ROOT_DEVICE) instanceof Map<?, ?> existing) {
            Map<String, Object> root = new LinkedHashMap<>();
            existing.forEach((key, value) -> root.put(String.valueOf(key), value));
            applyBus(root, bus);
            devices.put(ROOT_DEVICE, root);
        } else if (bus != null) {
            devices.put(ROOT_DEVICE, rootDevice(spec, poolFor(spec), null));
        }
    }

    /** The pool {@code spec}'s disks are made on: the one it declares, else the default profile's root pool. */
    @NonNull String poolFor(@NonNull InstanceSpec spec) throws IOException {
        return IncusPools.poolFor(this.incus, spec.storagePool());
    }

    /** Read back what the daemon DECLARES for the root device after a write that set it. */
    void verifyRootDiskDeclared(@NonNull InstanceSpec spec) throws IOException {
        Integer declared = spec.rootDiskGb();
        if (declared == null) {
            return;
        }
        Integer actual = rootDiskGb(spec);
        if (actual == null || !actual.equals(declared)) {
            throw new IOException("Root disk of '" + spec.handle() + "' was accepted at "
                + declared + "GiB but the daemon reports " + actual + "GiB");
        }
    }

    @Nullable Integer rootDiskGb(@NonNull InstanceSpec spec) throws IOException {
        return rootSizeOf(this.incus.instance(spec.handle()));
    }

    /** @return the size the instance's own root device declares, null where it declares none */
    static @Nullable Integer rootSizeOf(@NonNull Map<String, Object> instance) {
        if (instance.get("devices") instanceof Map<?, ?> devices
                && devices.get(ROOT_DEVICE) instanceof Map<?, ?> root) {
            return IncusDefinitions.parseSizeGb(root.get("size"));
        }
        return null;
    }

    /**
     * The daemon's OBSERVED root-disk figures, straight out of the instance state.
     *
     * AIDEV-NOTE: {@code total} is 0 when the workload declares no root size, and it is
     * passed through as 0 rather than substituted with the pool's capacity. A workload with
     * no enforced ceiling genuinely has no percentage, and inventing one would produce a
     * reassuring "3% used" for storage nothing is rationing.
     */
    RootDiskUsageSupport.@Nullable DiskUsage rootDiskUsage(@NonNull InstanceSpec spec)
            throws IOException {
        Map<String, Object> state;
        try {
            state = this.incus.instanceState(spec.handle());
        } catch (IncusClient.ApiException e) {
            if (e.isNotFound()) {
                return null;   // observed absent: no workload to measure
            }
            throw e;
        }
        if (!"Running".equalsIgnoreCase(String.valueOf(state.get("status")))) {
            return null;
        }
        if (!(state.get("disk") instanceof Map<?, ?> disks
                && disks.get(ROOT_DEVICE) instanceof Map<?, ?> root)) {
            return null;
        }
        Object usage = root.get("usage");
        if (!(usage instanceof Number used)) {
            return null;   // no figure is not a zero figure
        }
        long total = root.get("total") instanceof Number number ? number.longValue() : 0;
        return new RootDiskUsageSupport.DiskUsage(used.longValue(), Math.max(0, total));
    }

    /**
     * Brings a root size an operator just saved to an EXISTING workload: a system container's on a btrfs pool is
     * written and verified on its pool in the save, running or stopped, or the save is refused in words with Incus as
     * it was; a virtual machine's, and a raise or a first size of a container's on another pool or on one the daemon
     * does not list, wait for a stopped deploy as on origin, a lowering of the latter refused (IncusRootLimit). A
     * workload the daemon does not hold yet is made at its size by its first deploy.
     *
     * @param keptGb the size the record keeps should the save be refused, for the words of an undo that failed
     * @param bound  the longest the change may take ({@link IncusRootLimit#BOUND}), its one deadline made here as the
     *               save's host work starts; an undo takes one more
     * @return how to put back what Incus held before, nothing where nothing was written
     * @throws Violations the refusal in words, the root as it was or what it holds said
     * @throws IOException when the daemon cannot be asked
     */
    RootDiskSizeSupport.@NonNull Undo changeRootDisk(@NonNull InstanceSpec spec, int sizeGb, @Nullable Integer keptGb,
                                                     @NonNull Duration bound) throws IOException {
        Now.Deadline within = Now.deadline(bound);
        Map<String, Object> instance;
        try {
            instance = this.incus.until(within).instance(spec.handle());
        } catch (IncusClient.ApiException e) {
            if (e.isNotFound()) {
                return RootDiskSizeSupport.Undo.NOTHING;
            }
            throw e;
        }
        if (this.type != IncusWorkloadType.CONTAINER) {
            return RootDiskSizeSupport.Undo.NOTHING;
        }
        String pool = poolOf(instance, spec);
        IncusRootLimit.Change change = limit(spec, pool, this.incus, bound, ProgressSink.SILENT,
            poolKind(pool, this.incus.until(within))).change(IncusRootLimit.Purpose.SAVE, sizeGb, keptGb, within);
        if (change.refused() != null) {
            throw refusal(sizeGb, change.refused());
        }
        return change.undo();
    }

    /**
     * Refuses, before anything of the workload is replaced, content landed as the container {@code landed} that the
     * root's size standing afterwards (what {@code before} holds, which the replace puts back) would not hold with room
     * to spare, and only where that size is smaller than the one the content was taken under, or the content was taken
     * under none: judged on the pool's read of {@code landed} through the gate; a size at or above the stand-in's is
     * left to Incus as before.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-08 (Incus 7.3, btrfs): a refresh copy onto a root whose size is below
     * what the copy holds (611 MiB into 400 MiB) rsyncs into it until "Disk quota exceeded", the root then full at its
     * limit and the restore failed half-way, so a size lowered since the backup was taken (which only a btrfs root can
     * be) is refused here instead; a native snapshot's restore brings the snapshot's own size back with its content
     * (2 GiB with 611 MiB over a size of 400 MiB), so it never needs this.
     * AIDEV-NOTE: the stand-in carries the root size the workload had when its backup was taken (the import overrides
     * no root key). Where the size that stands is at or above it, the content fits by construction, as on every
     * restore before a size could be lowered (origin 930161f5d): nothing is read and nothing refused, so a server whose
     * helper cannot read a root, or a pool that is counting, restores exactly as before (third review of 2026-12-08).
     * A smaller standing size needs a pool that can be read; a stand-in with none under a standing one is judged where
     * the pool can be read and restored as before, said unverified, where it cannot (IncusRootLimit's one rule).
     *
     * @throws Violations the refusal in words naming what the backup holds, the size and the smallest that would hold
     * @throws IOException when the daemon cannot be asked
     */
    void requireRootHolds(@NonNull InstanceSpec spec, @NonNull Map<String, Object> before, @NonNull String landed)
            throws IOException {
        Integer size = rootSizeOf(before);
        if (this.type != IncusWorkloadType.CONTAINER || size == null) {
            return;
        }
        Integer taken = rootSizeOf(this.incus.instance(landed));
        if (taken != null && size >= taken) {
            return;
        }
        Now.Deadline within = Now.deadline(IncusRootLimit.BOUND);
        String pool = poolOf(before, spec);
        Microcopy refused = limit(spec, pool, this.incus, IncusRootLimit.BOUND, ProgressSink.SILENT,
            poolKind(pool, this.incus.until(within))).holds(landed, size, taken, within);
        if (refused != null) {
            throw Violations.ofForm(refused);
        }
    }

    /** @return the refusal on the root disk setting */
    private static @NonNull Violations refusal(int sizeGb, @NonNull Microcopy words) {
        return Violations.ofField(RootDisk.SETTING, sizeGb, words);
    }

    /** Says what a deploy did not do to the root, or did to repair it, on its run, to whoever asked, and in the log. */
    private static void report(@NonNull ProgressSink progress, @NonNull InstanceSpec spec, @NonNull Microcopy words) {
        String text = HohenheimViolations.textOf(words);
        Blast.log("INCUS ROOT DISK:", spec.handle(), "-", text);
        progress.reportProgressMessage(text);
        OperationTold.tell(words);
    }

    /** @return the count of a root disk's pool this lane's deploy waits for, telling {@code progress} */
    private @NonNull IncusRootDiskCount count(@NonNull IncusClient client, @NonNull ProgressSink progress) {
        return new IncusRootDiskCount(client, this.runtime.serverName(), progress, IncusRootDiskCount.BUDGET);
    }

    /** @return the gate of {@code spec}'s root on {@code pool}, its repairs said on {@code progress} */
    private @NonNull IncusRootLimit limit(@NonNull InstanceSpec spec, @NonNull String pool, @NonNull IncusClient client,
                                          @NonNull Duration bound, @NonNull ProgressSink progress,
                                          IncusRootLimit.@NonNull Kind kind) {
        return new IncusRootLimit(this, client, count(client, progress), spec, pool, kind, bound,
            words -> report(progress, spec, words));
    }

    /**
     * @return what this lane's root on {@code pool} lets the gate read: a quota group for a system container's on a
     *         pool the daemon lists as btrfs; grown for a machine's or a container's on a pool it lists with another
     *         driver (a raise while stopped, a lowering refused); unlisted for a container's on a pool the daemon does
     *         not list, whose kind is unknown, grown as on origin with only a lowering refused
     */
    private IncusRootLimit.@NonNull Kind poolKind(@NonNull String pool, @NonNull IncusClient client)
            throws IOException {
        if (this.type != IncusWorkloadType.CONTAINER) {
            return IncusRootLimit.Kind.GROWN;
        }
        Boolean btrfs = count(client, ProgressSink.SILENT).onBtrfs(pool);
        return btrfs == null ? IncusRootLimit.Kind.UNLISTED
            : btrfs ? IncusRootLimit.Kind.QUOTA_GROUP : IncusRootLimit.Kind.GROWN;
    }

    /** @return the pool the root disk lives on, which a resize never moves: the device's, else the spec's */
    private @NonNull String poolOf(@NonNull Map<String, Object> instance, @NonNull InstanceSpec spec)
            throws IOException {
        String found = poolOf(instance, ROOT_DEVICE);
        return found != null ? found : poolFor(spec);
    }

    /**
     * Bring an EXISTING workload's root disk to its declared size where a deploy may.
     *
     * A declaration that already matches costs the instance read and, for a container, one read of its root's usage
     * (a count a failed deploy left undone is retried there: IncusRootDiskCount.settleUnread), said and never thrown;
     * a declaration that is absent leaves the daemon alone entirely (the knob is opt-in, and clearing it must not
     * silently shrink anything).
     *
     * AIDEV-NOTE: a system container's root on a btrfs pool (G2b, 2026-12-08): a deploy changes nothing by itself and
     * never fails on its root. It never writes a RUNNING container's limit (the operator's save does that) and never
     * LOWERS one (third review: origin refused a lowering at deploy); a stored size below what Incus holds is kept and
     * said with both sizes, saving the size applying it. Only a stopped one whose stored size is above Incus's (or
     * Incus holds none) goes through the judged change, as origin raised, unjudged and said where the pool cannot be
     * read; every refusal, failure or size below use is said on the run and in the log while the deploy goes on, and
     * so is a size Incus holds that a save interrupted between its write and its read-back left apart from the record.
     * A container on another pool, or on one the daemon does not list, is grown while stopped as on origin, a first
     * size included. Before (origin d2763f72f) such a running root failed the deploy, a stopped one was written
     * unjudged, and an uncounted pool failed the deploy.
     * AIDEV-NOTE: known limitation, and it belongs to the daemon rather than to us. If
     * something OUTSIDE this product grows a RUNNING instance's root device, Incus 7.3
     * records the new size and does not apply it, and every API read-back then echoes
     * the recorded value. This reconcile would see "already at the declared size" and
     * skip -- correctly, by every fact it can obtain. Refusing a running grow HERE is
     * what keeps the product from creating that state; it cannot repair one it did not
     * create. The only detection is inside the guest.
     *
     * @throws IOException for a root that is no quota group, as before: a running one that differs, a shrink, or a
     *                     daemon that refuses; for a container's root only a real interrupt
     */
    void reconcileRootDisk(@NonNull InstanceSpec spec, @NonNull ProgressSink progress) throws IOException {
        Integer declared = spec.rootDiskGb();
        if (declared == null) {
            return;
        }
        Map<String, Object> instance = this.incus.instance(spec.handle());
        Integer current = rootSizeOf(instance);
        if (current != null && current.equals(declared)) {
            if (this.type == IncusWorkloadType.CONTAINER) {
                settleAtSize(spec, instance, declared, progress);
            }
            return;
        }
        if (this.type != IncusWorkloadType.CONTAINER) {
            grow(spec, poolOf(instance, spec), declared, progress, IncusRootLimit.Kind.GROWN);
            return;
        }
        String pool;
        IncusRootLimit.Kind kind;
        try {
            pool = poolOf(instance, spec);
            kind = poolKind(pool, this.incus);
        } catch (IOException | RuntimeException failed) {
            if (failed instanceof IOException io) {
                IncusRootLimit.rethrowIfInterrupted(io);
            }
            kept(progress, spec, current, declared, HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
                .withArg("said", HohenheimViolations.reasonOf(failed)));
            return;
        }
        if (kind == IncusRootLimit.Kind.QUOTA_GROUP) {
            reconcileLimit(spec, pool, current, declared, progress);
        } else {
            grow(spec, pool, declared, progress, kind);
        }
    }

    /** Grows a root that is no quota group to {@code declared}, as before: only while stopped, never smaller. */
    private void grow(@NonNull InstanceSpec spec, @NonNull String pool, int declared, @NonNull ProgressSink progress,
                      IncusRootLimit.@NonNull Kind kind) throws IOException {
        limit(spec, pool, this.incus, IncusRootLimit.BOUND, progress, kind).grow(declared,
            this.runtime.status(spec.handle()).state());
        count(this.incus, progress).settle(spec.handle(), pool, this.type);
    }

    /** A container's root already at its declared size: a count an earlier deploy left undone retried, said. */
    private void settleAtSize(@NonNull InstanceSpec spec, @NonNull Map<String, Object> instance, int declared,
                              @NonNull ProgressSink progress) throws InterruptedIOException {
        try {
            count(this.incus, progress).settleUnread(spec.handle(), poolOf(instance, spec), this.type);
        } catch (IOException failed) {
            IncusRootLimit.rethrowIfInterrupted(failed);
            report(progress, spec, HohenheimMicrocopy.INSTANCE.of("root_disk_unverified")
                .withArg("size", ByteUnit.GIGABYTE.bytes(declared)).withArg("reason", DeployFailure.reasonOf(failed)));
        }
    }

    /** {@link #reconcileRootDisk} of a quota-group root whose size differs from the declared one: said, not thrown. */
    private void reconcileLimit(@NonNull InstanceSpec spec, @NonNull String pool, @Nullable Integer current,
                                int declared, @NonNull ProgressSink progress) throws InterruptedIOException {
        Microcopy reason;
        try {
            if (current != null && declared < current) {
                reason = HohenheimMicrocopy.VIOLATIONS.of("root_disk_deploy_lowers");
            } else if (this.runtime.status(spec.handle()).state() != ContainerState.STOPPED) {
                reason = HohenheimMicrocopy.VIOLATIONS.of("root_disk_runs");
            } else {
                IncusRootLimit.Change change = limit(spec, pool, this.incus, IncusRootLimit.BOUND, progress,
                    IncusRootLimit.Kind.QUOTA_GROUP)
                    .change(IncusRootLimit.Purpose.DEPLOY, declared, null, Now.deadline(IncusRootLimit.BOUND));
                if (change.refused() == null) {
                    return;
                }
                if (change.written()) {
                    report(progress, spec, HohenheimMicrocopy.INSTANCE.of("root_disk_unverified")
                        .withArg("size", ByteUnit.GIGABYTE.bytes(declared)).withArg("reason", change.refused()));
                    return;
                }
                reason = change.refused();
            }
        } catch (IOException failed) {
            IncusRootLimit.rethrowIfInterrupted(failed);
            reason = HohenheimMicrocopy.VIOLATIONS.of("root_disk_daemon_failed")
                .withArg("said", HohenheimViolations.reasonOf(failed));
        }
        kept(progress, spec, current, declared, reason);
    }

    /** Says on the run that the root keeps {@code current}, not {@code declared}, and why. */
    private static void kept(@NonNull ProgressSink progress, @NonNull InstanceSpec spec, @Nullable Integer current,
                             int declared, @NonNull Microcopy reason) {
        report(progress, spec, HohenheimMicrocopy.INSTANCE.of("root_disk_kept")
            .withArg("size", ByteUnit.GIGABYTE.bytes(declared))
            .withArg("current", RootDiskSizeSupport.sizeOf(current, true))
            .withArg("reason", reason));
    }

    // -- extra devices -------------------------------------------------------------

    /**
     * Refuse a workload whose pool the daemon does not hold, or whose pool has no room for its declared root disk
     * and the {@code landing} data disks whose volume is not on it yet: THE pool gate of a create, an import and a
     * new disk (IncusPools).
     */
    void requirePlaceable(@NonNull InstanceSpec spec, @NonNull Collection<String> landing) throws IOException {
        String server = this.runtime.serverLabel();
        if (landing.isEmpty()) {
            IncusPools.requirePlaceable(server, this.incus, spec.storagePool(), spec.rootDiskGb(), 0);
            return;
        }
        IncusPools.Placed placed = IncusPools.placeOn(server, this.incus, spec.storagePool());
        long need = spec.rootDiskGb() == null ? 0 : ByteUnit.GIGABYTE.bytes(spec.rootDiskGb());
        for (String device : landing) {
            Integer sizeGb = spec.dataDisksGb().get(device);
            if (sizeGb != null
                    && this.incus.customVolume(placed.name(), IncusInstanceRuntime.volumeNameOf(spec, device)) == null) {
                need = Math.addExact(need, ByteUnit.GIGABYTE.bytes(sizeGb));
            }
        }
        IncusPools.requireRoom(placed, need, IncusPools.noRoom(server, placed));
    }

    void ensureDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
            throws IOException {
        String pool = poolFor(spec);
        String volumeName = IncusInstanceRuntime.volumeNameOf(spec, deviceName);
        Map<String, Object> existing = this.incus.customVolume(pool, volumeName);
        if (existing == null) {
            // A disk not made yet asks its pool for its whole size first, in words, before the daemon is asked.
            IncusPools.requirePlaceable(this.runtime.serverLabel(), this.incus, spec.storagePool(), null,
                ByteUnit.GIGABYTE.bytes(sizeGb));
            this.incus.createCustomVolume(pool, blockVolume(spec, volumeName, sizeGb));
        } else {
            requireOwnedVolume(spec, volumeName, existing);
        }

        putDevice(spec.handle(), deviceName, diskDevice(spec, pool, volumeName));
        requireDevicePresent(spec.handle(), deviceName);
    }

    /**
     * @return the create body of a data disk's block volume of {@code sizeGb} for {@code spec}, its owner labels
     *         stamped at create: a crash between volume and device leaves it attributable, a same-named stranger
     *         refused
     */
    static @NonNull Map<String, Object> blockVolume(@NonNull InstanceSpec spec, @NonNull String volumeName,
                                                    int sizeGb) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("size", sizeGb + "GiB");
        spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", volumeName);
        definition.put("content_type", "block");
        definition.put("config", config);
        return definition;
    }

    /** @return the device attaching the data disk volume {@code volumeName} of {@code pool} on {@code spec}'s bus */
    static @NonNull Map<String, Object> diskDevice(@NonNull InstanceSpec spec, @NonNull String pool,
                                                   @NonNull String volumeName) {
        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "disk");
        device.put("pool", pool);
        device.put("source", volumeName);
        applyBus(device, diskBus(spec.guestDrivers()));
        return device;
    }

    void resizeDisk(@NonNull InstanceSpec spec, @NonNull String deviceName, int sizeGb)
            throws IOException {
        String pool = poolFor(spec);
        String volumeName = IncusInstanceRuntime.volumeNameOf(spec, deviceName);
        Map<String, Object> existing = this.incus.customVolume(pool, volumeName);
        if (existing == null) {
            throw new IOException("Volume '" + volumeName + "' does not exist on pool '"
                + pool + "'; nothing to resize");
        }
        requireOwnedVolume(spec, volumeName, existing);
        Integer grownFrom = existing.get("config") instanceof Map<?, ?> stated
            ? IncusDefinitions.parseSizeGb(stated.get("size")) : null;
        if (grownFrom != null && sizeGb > grownFrom) {
            // A grown disk asks its pool for what it grows by, as a new one asks for its whole size.
            IncusPools.requirePlaceable(this.runtime.serverLabel(), this.incus, spec.storagePool(), null,
                ByteUnit.GIGABYTE.bytes(sizeGb - grownFrom));
        }
        Map<String, Object> config = new LinkedHashMap<>();
        if (existing.get("config") instanceof Map<?, ?> current) {
            current.forEach((key, value) -> config.put(String.valueOf(key), value));
        }
        config.put("size", sizeGb + "GiB");
        this.incus.updateCustomVolume(pool, volumeName, Map.of("config", config));
        // Read-back verification: "the API said yes" and "the daemon did it" are
        // independent facts for a resize too.
        Integer actual = diskSizeGb(spec, deviceName);
        if (actual == null || actual != sizeGb) {
            throw new IOException("Resize of volume '" + volumeName + "' to " + sizeGb
                + "GiB did not take: the daemon reports " + actual + "GiB");
        }
    }

    void ensureNic(@NonNull InstanceSpec spec, @NonNull String deviceName) throws IOException {
        // The same throwing appliers as the primary NIC: ACL verified in the daemon,
        // the extra bridge verified managed-with-subnet, BEFORE the device lands.
        this.runtime.ensureSharedObjects(true);
        putDevice(spec.handle(), deviceName,
            this.policy.extraNicDevice(this.egress, spec.networkLimitMbit()));
        this.runtime.verifyIsolated(spec);
    }

    /**
     * AIDEV-NOTE: the boot-order policy is ENCODED here, not exposed as a knob, and the
     * numbers are the measured ones from docs/prepare-windows-template.md step 5: the
     * firmware only lists a CD that carries a boot.priority, and the DISK must hold the
     * HIGHER one -- while it is blank the firmware falls through to the CD, and the
     * moment the OS makes it bootable the installer stops being re-entered from the
     * media (booting the CD first again after the first-phase reboot strands Windows
     * Setup on its "started an upgrade" question, a full boot cycle to discover).
     */
    void ensureCdrom(@NonNull InstanceSpec spec, @NonNull String deviceName,
                     @NonNull String mediaVolume) throws IOException {
        if (this.type != IncusWorkloadType.VIRTUAL_MACHINE) {
            throw new IOException("Instance '" + spec.handle() + "' is a "
                + this.type.apiType() + "; only a virtual machine can boot install media");
        }
        String pool = managedPoolName();
        Map<String, Object> media = this.incus.customVolume(pool, mediaVolume);
        if (media == null) {
            throw new IOException("Install media volume '" + mediaVolume + "' does not"
                + " exist on pool '" + pool + "' of this host; import the ISO on this"
                + " host first (the media surface on the host record).");
        }
        if (!"iso".equals(media.get("content_type"))) {
            throw new IOException("Volume '" + mediaVolume + "' on pool '" + pool
                + "' is not an ISO volume (content_type "
                + media.get("content_type") + "); refusing to attach it as install media");
        }
        Map<String, Object> cdrom = new LinkedHashMap<>();
        cdrom.put("type", "disk");
        cdrom.put("pool", pool);
        cdrom.put("source", mediaVolume);
        cdrom.put("boot.priority", CDROM_BOOT_PRIORITY);
        applyBus(cdrom, mediaBus(spec.guestDrivers()));
        putDevice(spec.handle(), deviceName, cdrom);
        ensureRootBootPriority(spec);
        requireDevicePresent(spec.handle(), deviceName);
    }

    /** What separates a card row's further functions from the row's own device name: {@code gpu--1}. */
    static final String FUNCTION_SEPARATOR = InstanceDeviceModel.FUNCTION_SEPARATOR;

    /**
     * The mode a shared graphics card's files, and the door to computing on it, have in a container.
     *
     * AIDEV-NOTE: a container runs no udev, so what Incus makes keeps the owner Incus gives it, root:root 0660 where
     * nothing else is said, and no account in the container opens it. On an ordinary machine udev gives the render
     * file to the group render, with 0666 (systemd's own rule, Arch) or 0660 (Debian). The group cannot be used here:
     * its number differs per system and Incus takes a number (gid). 0666 is the one mode that opens the file for every
     * account whatever the system inside, and it is what systemd's own rule gives the render file and /dev/kfd. Incus'
     * {@code gpu} has one mode for all files of the card, so its card file (cardN, 0660 of group video elsewhere)
     * gets it too. Who is inside the container is the app's own business; who may reach the card is decided by giving
     * it. The option is a container's alone: Incus refuses it for a virtual machine.
     */
    static final String SHARED_CARD_MODE = "0666";

    /**
     * AIDEV-NOTE: a card's functions are ONE row. A {@code pci} device hands a virtual machine exactly the one
     * address it names, so every further function of a card given as one is a {@code pci} device of its own named
     * {@code <row>--<n>}: written, read back, taken back and copied as part of its row, never as a row of its own
     * ({@link #importedDevices}). A {@code gpu} device is different: Incus itself hands the machine every member of
     * the card's IOMMU group that shares its slot (its sound output), so those are NOT written again; written twice,
     * the start fails with "vfio 0000:03:00.1: device is already attached" (seen on lambik, Incus 7.3, 2026-12-05).
     * A group mate in ANOTHER slot is still a device of its own.
     */
    void ensureServerDevice(@NonNull InstanceSpec spec, @NonNull String deviceName, @NonNull GivenDevice device)
            throws IOException {
        Map<String, Map<String, Object>> written = new LinkedHashMap<>();
        Map<String, Object> main = new LinkedHashMap<>();
        main.put("type", device.type().incusType());
        switch (device.type()) {
            case GPU -> {
                main.put("gputype", "physical");
                main.put("pci", device.addresses().getFirst());
                if (device.shared()) {
                    main.put("mode", SHARED_CARD_MODE);
                }
            }
            case CARD -> main.put("address", device.addresses().getFirst());
            case USB -> {
                main.put("vendorid", device.vendorId());
                main.put("productid", device.productId());
                if (device.serial() != null && !device.serial().isBlank()) {
                    main.put("serial", device.serial());
                }
                // Optional: the workload starts and runs without it, and gets it back when it is plugged in again.
                main.put("required", "false");
            }
            case DRIVE -> main.put("source", device.path());
            case DEVICE_FILE -> {
                main.put("source", device.path());
                main.put("path", device.path());
            }
            case DISK, NIC, CDROM -> throw new IOException("A " + device.type().token() + " is the app's own device,"
                + " never one of its server's");
        }
        written.put(deviceName, main);
        // A whole card's further functions go with it; a shared graphics card is the server's and stays whole there.
        if (!device.shared() && (device.type() == DeviceType.GPU || device.type() == DeviceType.CARD)) {
            String slot = slotOf(device.addresses().getFirst());
            for (int index = 1; index < device.addresses().size(); index++) {
                String address = device.addresses().get(index);
                if (device.type() == DeviceType.GPU && slot.equals(slotOf(address))) {
                    continue;
                }
                written.put(deviceName + FUNCTION_SEPARATOR + index,
                    new LinkedHashMap<>(Map.of("type", "pci", "address", address)));
            }
        }
        // The door is part of the card's row, named as a further function is: taken back, copied and restored with it.
        // Not required: the container starts without it where the server's driver did not make it, and gets it then.
        for (String door : device.doors()) {
            written.put(deviceName + FUNCTION_SEPARATOR + door.substring(door.lastIndexOf('/') + 1),
                new LinkedHashMap<>(Map.of("type", DeviceType.DEVICE_FILE.incusType(), "source", door, "path", door,
                    "mode", SHARED_CARD_MODE, "required", "false")));
        }
        this.incus.editInstance(spec.handle(), (config, devices) -> {
            devices.keySet().removeIf(name -> String.valueOf(name).startsWith(deviceName + FUNCTION_SEPARATOR));
            devices.putAll(written);
        });
        for (String name : written.keySet()) {
            requireDevicePresent(spec.handle(), name);
        }
    }

    /** @return a PCI address without its function: {@code 0000:03:00} of {@code 0000:03:00.1} */
    static @NonNull String slotOf(@NonNull String address) {
        int dot = address.lastIndexOf('.');
        return dot < 0 ? address : address.substring(0, dot);
    }

    /**
     * @return the kind of a device of the server an instance definition holds under {@code name} as
     *         {@link #ensureServerDevice} writes it, null for any other device and for a card's further function
     */
    static @Nullable DeviceType givenTypeOf(@NonNull String name, @NonNull Map<?, ?> device) {
        if (name.contains(FUNCTION_SEPARATOR)) {
            return null;
        }
        return switch (String.valueOf(device.get("type"))) {
            case "gpu" -> DeviceType.GPU;
            case "pci" -> DeviceType.CARD;
            case "usb" -> DeviceType.USB;
            case "unix-char" -> DeviceType.DEVICE_FILE;
            case "disk" -> device.get("path") == null && device.get("pool") == null
                && device.get("source") instanceof String source && source.startsWith("/") ? DeviceType.DRIVE : null;
            default -> null;
        };
    }

    /**
     * Takes every device of the server a copy, or a restore as a new app, carried out of its definition (a card's
     * further functions with it): a device of the server has one holder, and the copy starts without it.
     */
    static void dropServerDevices(@NonNull Map<String, Object> devices) {
        List<String> rows = new ArrayList<>();
        devices.forEach((name, device) -> {
            if (device instanceof Map<?, ?> keys && givenTypeOf(name, keys) instanceof DeviceType type
                    && !type.keptByCopy()) {
                rows.add(name);
            }
        });
        devices.keySet().removeIf(name -> rows.stream().anyMatch(row -> name.equals(row)
            || name.startsWith(row + FUNCTION_SEPARATOR)));
    }

    /**
     * The modelled devices of an instance definition, read back by the import: an extra NIC (any NIC but the managed
     * {@link IncusNetworkPolicy#NIC} and a card on a network of one's own, which the spec's network cards write),
     * install media (the shape {@link #ensureCdrom} writes: a disk with a source volume, no mount path and the media
     * boot priority) and a data disk (the shape {@link #ensureDisk} writes: the same disk without that priority). The
     * root disk and mounted volumes carry a path and are no device rows.
     *
     * @return the devices in definition order
     */
    static @NonNull List<NativeSnapshotSupport.ImportedDevice> importedDevices(@NonNull Map<String, Object> instance) {
        return rowDevicesOf(instance).values().stream().map(NativeSnapshotSupport.HeldDevice::device).toList();
    }

    /**
     * THE reading of which devices of a definition a device row can name ({@link #importedDevices} says which), each
     * with its entry, its further functions' entries and what of its server it holds.
     *
     * @return by device name, in definition order
     */
    static @NonNull Map<String, NativeSnapshotSupport.HeldDevice> rowDevicesOf(@NonNull Map<String, Object> instance) {
        Map<String, NativeSnapshotSupport.HeldDevice> held = new LinkedHashMap<>();
        if (!(instance.get("devices") instanceof Map<?, ?> devices)) {
            return held;
        }
        devices.forEach((key, value) -> {
            String name = String.valueOf(key);
            NativeSnapshotSupport.ImportedDevice device = value instanceof Map<?, ?> keys ? rowDeviceOf(name, keys)
                : null;
            if (device == null) {
                return;
            }
            Map<String, Object> written = new LinkedHashMap<>();
            List<String> holds = new ArrayList<>();
            devices.forEach((other, entry) -> {
                String otherName = String.valueOf(other);
                if (otherName.equals(name) || otherName.startsWith(name + FUNCTION_SEPARATOR)) {
                    written.put(otherName, entry);
                    if (device.type().fromServer() && entry instanceof Map<?, ?> keys
                            && serverPartOf(keys) instanceof String part) {
                        holds.add(part);
                    }
                }
            });
            held.put(name, new NativeSnapshotSupport.HeldDevice(device, written, holds));
        });
        return held;
    }

    /**
     * {@link #rowDevicesOf}, keeping only a device exactly as a deploy writes it for its row: a data disk as
     * {@link #ensureDisk} writes it (a pool, this app's own volume of its name, no path) and install media as
     * {@link #ensureCdrom} writes it (a pool, a volume, the media boot priority, no path).
     *
     * AIDEV-NOTE: a disk an operator or a profile wrote otherwise is no row's, so a restore never takes it off: Incus
     * adds no device of its own to a machine's definition (measured on daystrom 2026-12-09, Incus 7.3: a new VM holds
     * no local device, its agent and config drives live in its emulator only), but a hand-added
     * {@code source: cloud-init:config} or {@code source: agent:config} disk has no path and no pool.
     *
     * @return by device name, in definition order
     */
    static @NonNull Map<String, NativeSnapshotSupport.HeldDevice> ownRowDevicesOf(
            @NonNull Map<String, Object> instance) {
        String handle = String.valueOf(instance.get("name"));
        Map<String, NativeSnapshotSupport.HeldDevice> own = new LinkedHashMap<>();
        rowDevicesOf(instance).forEach((name, held) -> {
            Map<?, ?> entry = held.written().get(name) instanceof Map<?, ?> keys ? keys : Map.of();
            boolean written = switch (held.device().type()) {
                case DISK -> entry.get("pool") != null
                    && IncusInstanceRuntime.volumeNameOf(handle, name).equals(entry.get("source"));
                case CDROM -> entry.get("pool") != null;
                case NIC, GPU, CARD, USB, DRIVE, DEVICE_FILE -> true;
            };
            if (written) {
                own.put(name, held);
            }
        });
        return own;
    }

    /**
     * @return what of its server one entry {@link #ensureServerDevice} writes holds: a card's address, a USB device's
     *         identity, a file's path; null for none
     */
    private static @Nullable String serverPartOf(@NonNull Map<?, ?> entry) {
        return switch (String.valueOf(entry.get("type"))) {
            case "gpu" -> Texts.stringOrNull(entry.get("pci"));
            case "pci" -> Texts.stringOrNull(entry.get("address"));
            case "usb" -> entry.get("vendorid") instanceof String vendor
                    && entry.get("productid") instanceof String product
                ? HostDevices.usbIdentity(vendor, product, Texts.stringOrNull(entry.get("serial"))) : null;
            case "unix-char", "disk" -> Texts.stringOrNull(entry.get("source"));
            default -> null;
        };
    }

    /** @return the device a row can name that the definition holds under {@code name}, null for any other */
    private static NativeSnapshotSupport.@Nullable ImportedDevice rowDeviceOf(@NonNull String name,
                                                                            @NonNull Map<?, ?> device) {
        if ("nic".equals(device.get("type"))) {
            return IncusNetworkPolicy.NIC.equals(name) || NetworkCard.isOwnCard(device) ? null
                : new NativeSnapshotSupport.ImportedDevice(name, DeviceType.NIC, null);
        }
        if (givenTypeOf(name, device) instanceof DeviceType given) {
            return new NativeSnapshotSupport.ImportedDevice(name, given,
                given == DeviceType.DRIVE || given == DeviceType.DEVICE_FILE
                    ? Texts.stringOrNull(device.get("source")) : null);
        }
        if ("disk".equals(device.get("type")) && device.get("path") == null
                && device.get("source") instanceof String source && !source.isBlank()) {
            return new NativeSnapshotSupport.ImportedDevice(name,
                CDROM_BOOT_PRIORITY.equals(String.valueOf(device.get("boot.priority")))
                    ? DeviceType.CDROM : DeviceType.DISK, source);
        }
        return null;
    }

    /** @return the pool a device of the definition names, or null when it names none */
    static @Nullable String poolOf(@NonNull Map<String, Object> instance, @NonNull String deviceName) {
        return instance.get("devices") instanceof Map<?, ?> devices
                && devices.get(deviceName) instanceof Map<?, ?> device ? Texts.stringOrNull(device.get("pool")) : null;
    }

    /** Stamp the root disk's boot priority ABOVE the media's (see ensureCdrom's note), on its bus. */
    private void ensureRootBootPriority(@NonNull InstanceSpec spec) throws IOException {
        String handle = spec.handle();
        String bus = diskBus(spec.guestDrivers());
        Map<String, Object> instance = this.incus.instance(handle);
        if (instance.get("devices") instanceof Map<?, ?> devices
                && devices.get(ROOT_DEVICE) instanceof Map<?, ?> root
                && ROOT_BOOT_PRIORITY.equals(root.get("boot.priority"))
                && Objects.equals(bus, root.get(BUS_KEY))) {
            return;
        }
        this.incus.editInstance(handle, (config, devices) -> {
            Map<String, Object> root = new LinkedHashMap<>();
            if (devices.get(ROOT_DEVICE) instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> root.put(String.valueOf(key), value));
                applyBus(root, bus);
            } else {
                // No instance-level root override yet (the profile's root applies): mint
                // the minimal one so the priority has a device to ride on.
                root.putAll(rootDevice(spec, poolFor(spec), null));
            }
            root.put("boot.priority", ROOT_BOOT_PRIORITY);
            devices.put(ROOT_DEVICE, root);
        });
    }

    void removeDevice(@NonNull InstanceSpec spec, @NonNull String deviceName, boolean hasVolume)
            throws IOException {
        Map<String, Object> instance;
        try {
            instance = this.incus.instance(spec.handle());
        } catch (IncusClient.ApiException e) {
            if (!e.isNotFound()) {
                throw e;
            }
            instance = null;   // workload gone: only the volume can remain
        }
        if (instance != null && instance.get("devices") instanceof Map<?, ?> devices
                && devices.keySet().stream().anyMatch(name -> String.valueOf(name).equals(deviceName)
                    || String.valueOf(name).startsWith(deviceName + FUNCTION_SEPARATOR))) {
            // A card row's further functions go with it.
            this.incus.editInstance(spec.handle(), (config, current) -> current.keySet().removeIf(name ->
                String.valueOf(name).equals(deviceName)
                    || String.valueOf(name).startsWith(deviceName + FUNCTION_SEPARATOR)));
        }
        if (hasVolume) {
            deleteVolumes(spec, List.of(deviceName));
        }
    }

    void deleteVolumes(@NonNull InstanceSpec spec, @NonNull List<String> deviceNames)
            throws IOException {
        String pool = poolFor(spec);
        for (String deviceName : deviceNames) {
            String volumeName = IncusInstanceRuntime.volumeNameOf(spec, deviceName);
            Map<String, Object> existing = this.incus.customVolume(pool, volumeName);
            if (existing == null) {
                continue;   // observed absent, which is what delete exists to establish
            }
            // Never a stranger's data over a name collision -- the volume-side twin of
            // the workload attribution refusal.
            requireOwnedVolume(spec, volumeName, existing);
            try {
                this.incus.deleteCustomVolume(pool, volumeName);
            } catch (IncusClient.ApiException e) {
                if (!e.isNotFound()) {
                    throw e;
                }
            }
            if (this.incus.customVolume(pool, volumeName) != null) {
                throw new IOException("Volume '" + volumeName + "' still exists on pool '"
                    + pool + "' after its delete was accepted");
            }
        }
    }

    @Nullable Integer diskSizeGb(@NonNull InstanceSpec spec, @NonNull String deviceName)
            throws IOException {
        Map<String, Object> volume = this.incus.customVolume(poolFor(spec),
            IncusInstanceRuntime.volumeNameOf(spec, deviceName));
        if (volume == null || !(volume.get("config") instanceof Map<?, ?> config)) {
            return null;
        }
        return IncusDefinitions.parseSizeGb(config.get("size"));
    }

    /** Write ONE device onto the instance definition (read-modify-write, NIC untouched). */
    private void putDevice(@NonNull String handle, @NonNull String deviceName,
                           @NonNull Map<String, Object> device) throws IOException {
        this.incus.editInstance(handle, (config, devices) -> devices.put(deviceName, device));
    }

    /** Read the instance back and require the device the write just claimed to add. */
    private void requireDevicePresent(@NonNull String handle, @NonNull String deviceName)
            throws IOException {
        Map<String, Object> instance = this.incus.instance(handle);
        boolean present = instance.get("devices") instanceof Map<?, ?> devices
            && devices.get(deviceName) != null;
        if (!present) {
            throw new IOException("Device '" + deviceName + "' of '" + handle
                + "' was accepted but does not read back on the instance");
        }
    }

    /** @throws IOException when the volume's user.* labels do not attribute it to this record */
    static void requireOwnedVolume(@NonNull InstanceSpec spec,
                                   @NonNull String volumeName,
                                   @NonNull Map<String, Object> volume)
            throws IOException {
        OwnerLabels.Owner want = OwnerLabels.parse(spec.ownerLabels());
        OwnerLabels.Owner actual = IncusDefinitions.ownerOf(volume);
        if (!OwnerLabels.matches(actual, want)) {
            throw new IOException("REFUSED to touch volume '" + volumeName + "': the daemon"
                + " does not attribute it to this record ("
                + IncusDefinitions.foreignOwner(actual)
                + "). A same-named foreign volume is a name collision, not a leftover.");
        }
    }

    private @NonNull String managedPoolName() throws IOException {
        return IncusDefinitions.managedPoolName(this.incus);
    }
}
