package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusNetworkPolicy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import be.elevenways.hohenheim.instance.GuestDrivers;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.zenit.common.text.Texts;

import java.io.IOException;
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
    private static @Nullable Integer rootSizeOf(@NonNull Map<String, Object> instance) {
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

    void resizeRootDisk(@NonNull InstanceSpec spec, int sizeGb) throws IOException {
        resizeRootDisk(spec, sizeGb, ProgressSink.SILENT);
    }

    /**
     * Grow the stopped workload's root disk, then have its pool count what it holds before this returns.
     *
     * AIDEV-NOTE: on a btrfs pool the size is a quota group limit, and a first size on an existing container read 0
     * used until the pool's quota groups were counted again (Kumulus 2026-12-07, {@link IncusRootDiskCount}).
     */
    private void resizeRootDisk(@NonNull InstanceSpec spec, int sizeGb, @NonNull ProgressSink progress)
            throws IOException {
        ContainerState state = this.runtime.status(spec.handle()).state();
        if (state != ContainerState.STOPPED) {
            // The load-bearing guard, not a convenience: a running grow is ACCEPTED and
            // not performed, and the accepted config then blocks the correct retry.
            throw new IOException("REFUSED to resize the root disk of '" + spec.handle()
                + "': the workload is " + state + " and a root disk can only be resized"
                + " while it is STOPPED. Stop it and deploy again.");
        }
        Integer current = rootDiskGb(spec);
        if (current != null && sizeGb < current) {
            throw new IOException("REFUSED to shrink the root disk of '" + spec.handle()
                + "' from " + current + "GiB to " + sizeGb + "GiB: a root disk can only"
                + " grow. Create a smaller workload and migrate the data instead.");
        }
        // The pool the root disk already lives on stays its pool: a resize never moves it. Only the size (and the bus
        // the spec says) changes: what else the device carries, its boot priority above the media's, stays.
        String pool = poolOf(this.incus.instance(spec.handle()), ROOT_DEVICE);
        Map<String, Object> fresh = rootDevice(spec, pool != null ? pool : poolFor(spec), sizeGb);
        this.incus.editInstance(spec.handle(), (config, devices) -> {
            Map<String, Object> root = new LinkedHashMap<>();
            if (devices.get(ROOT_DEVICE) instanceof Map<?, ?> existing) {
                existing.forEach((key, value) -> root.put(String.valueOf(key), value));
            }
            root.putAll(fresh);
            applyBus(root, diskBus(spec.guestDrivers()));
            devices.put(ROOT_DEVICE, root);
        });
        Integer actual = rootDiskGb(spec);
        if (actual == null || actual != sizeGb) {
            throw new IOException("Resize of the root disk of '" + spec.handle() + "' to "
                + sizeGb + "GiB did not take: the daemon reports " + actual + "GiB");
        }
        count(progress).settle(spec.handle(), pool != null ? pool : poolFor(spec), this.type);
    }

    /** @return the count of a root disk's pool this lane's deploy waits for, telling {@code progress} */
    private @NonNull IncusRootDiskCount count(@NonNull ProgressSink progress) {
        return new IncusRootDiskCount(this.incus, this.runtime.serverName(), progress, IncusRootDiskCount.BUDGET);
    }

    /**
     * Bring an EXISTING workload's root disk to its declared size, or refuse by name.
     *
     * A declaration that already matches costs the instance read and, for a container, one read of its root's usage
     * (a count a failed deploy left undone is retried there: IncusRootDiskCount.settleUnread); a declaration that is
     * absent leaves the daemon alone entirely (the knob is opt-in, and clearing it must not silently shrink anything).
     *
     * AIDEV-NOTE: known limitation, and it belongs to the daemon rather than to us. If
     * something OUTSIDE this product grows a RUNNING instance's root device, Incus 7.3
     * records the new size and does not apply it, and every API read-back then echoes
     * the recorded value. This reconcile would see "already at the declared size" and
     * skip -- correctly, by every fact it can obtain. Refusing a running grow HERE is
     * what keeps the product from creating that state; it cannot repair one it did not
     * create. The only detection is inside the guest.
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
                String pool = poolOf(instance, ROOT_DEVICE);
                count(progress).settleUnread(spec.handle(), pool != null ? pool : poolFor(spec), this.type);
            }
            return;
        }
        resizeRootDisk(spec, declared, progress);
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
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("size", sizeGb + "GiB");
            // The attribution doctrine holds for volumes exactly as for workloads:
            // owner labels land at CREATE, so a crash between volume and device leaves
            // the volume attributable and a same-named stranger is refused below.
            spec.ownerLabels().forEach((key, value) -> config.put(USER_PREFIX + key, value));
            Map<String, Object> definition = new LinkedHashMap<>();
            definition.put("name", volumeName);
            definition.put("content_type", "block");
            definition.put("config", config);
            this.incus.createCustomVolume(pool, definition);
        } else {
            requireOwnedVolume(spec, volumeName, existing);
        }

        Map<String, Object> device = new LinkedHashMap<>();
        device.put("type", "disk");
        device.put("pool", pool);
        device.put("source", volumeName);
        applyBus(device, diskBus(spec.guestDrivers()));
        putDevice(spec.handle(), deviceName, device);
        requireDevicePresent(spec.handle(), deviceName);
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
    static final String FUNCTION_SEPARATOR = "--";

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
     * {@link IncusNetworkPolicy#NIC}), install media (the shape {@link #ensureCdrom} writes: a disk with a source
     * volume, no mount path and the media boot priority) and a data disk (the shape {@link #ensureDisk} writes: the
     * same disk without that priority). The root disk and mounted volumes carry a path and are no device rows.
     *
     * @return the devices in definition order
     */
    static @NonNull List<NativeSnapshotSupport.ImportedDevice> importedDevices(@NonNull Map<String, Object> instance) {
        List<NativeSnapshotSupport.ImportedDevice> imported = new ArrayList<>();
        if (instance.get("devices") instanceof Map<?, ?> devices) {
            devices.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (!(value instanceof Map<?, ?> device)) {
                    return;
                }
                if ("nic".equals(device.get("type"))) {
                    if (!IncusNetworkPolicy.NIC.equals(name)) {
                        imported.add(new NativeSnapshotSupport.ImportedDevice(name, DeviceType.NIC, null));
                    }
                } else if (givenTypeOf(name, device) instanceof DeviceType given) {
                    imported.add(new NativeSnapshotSupport.ImportedDevice(name, given,
                        given == DeviceType.DRIVE || given == DeviceType.DEVICE_FILE
                            ? Texts.stringOrNull(device.get("source")) : null));
                } else if ("disk".equals(device.get("type")) && device.get("path") == null
                        && device.get("source") instanceof String source && !source.isBlank()) {
                    imported.add(new NativeSnapshotSupport.ImportedDevice(name,
                        CDROM_BOOT_PRIORITY.equals(String.valueOf(device.get("boot.priority")))
                            ? DeviceType.CDROM : DeviceType.DISK, source));
                }
            });
        }
        return imported;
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
