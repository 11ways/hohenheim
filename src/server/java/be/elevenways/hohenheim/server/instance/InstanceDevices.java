package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.host.CardCompute;
import be.elevenways.hohenheim.server.host.CardsApart;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.DeviceAttachSupport;
import be.elevenways.hohenheim.server.runtime.GivenDevice;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.runtime.RootDiskSizeSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Attach, resize and detach instance devices (extra disks and NICs) as DESIRED-STATE
 * rows reconciled onto the daemon: the row write charges the reservation ledger
 * adjacent to it (InstanceDeviceQuota), the daemon work follows, and a daemon refusal
 * reverts the row so the ledger never counts what the daemon does not carry. An
 * ABSENT workload takes the row alone -- deploy's reconcile materializes it, the same
 * desired-state contract as config files.
 *
 * Capability honesty: a runtime without {@link DeviceAttachSupport} refuses BY NAME
 * ({@code devices_unsupported}); nothing is stored for a driver that could never
 * honour it.
 */
public final class InstanceDevices {

    /**
     * THE capability every device operation demands on the device's instance; the write gate ({@link #target}) and
     * the render faces below ask this one name.
     */
    private static final String DEVICE_CAPABILITY = HohenheimCapabilities.CONFIG;

    private final @NonNull InstanceService instances;

    public InstanceDevices() {
        this(new InstanceService());
    }

    public InstanceDevices(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * The render face of the device write gate for one instance: whether an attach, resize or detach on it would pass
     * the capability check every mutator makes first.
     *
     * AIDEV-NOTE: rides the request memo ({@code reachesRecord}) because a list asks it per rendered row; the write
     * gate keeps the fresh walk. Same capability, so the offer and the refusal cannot drift.
     */
    public static boolean mayChangeDevicesOf(@NonNull AccessContext access, @Nullable Integer instanceId) {
        return HohenheimAccess.reachesRecord(access, InstanceModel.MODEL_ID, instanceId, DEVICE_CAPABILITY);
    }

    /**
     * The record-less render face of the device write gate: whether the principal could attach a device to ANY
     * instance, which is what a create offered without a target instance asks.
     */
    public static boolean mayChangeAnyDevices(@NonNull AccessContext access) {
        return HohenheimAccess.reachesAny(access, InstanceModel.MODEL_ID, DEVICE_CAPABILITY);
    }

    /** The refusal of a data disk added or taken away while a backup of its guest is sent (InstancePurges). */
    private static final String DISKS_WHILE_SENDING = "borg_backup_sending_disks";

    /**
     * Attach a data disk of {@code sizeGb} under quota.
     *
     * @throws Violations {@code devices_unsupported}, {@code device_exists},
     *         {@code disk_quota_reached}, {@code device_attach_failed}, plus the
     *         model's name/size invariants
     */
    public void attachDisk(int instanceId, @NonNull String name, int sizeGb) {
        Target target = this.target(instanceId);
        Resolved resolved = target.resolved();
        DeviceAttachSupport support = target.support();
        requireAbsentRow(instanceId, name);
        InstancePurges.requireNotHeldForBorg(resolved.row(), DISKS_WHILE_SENDING);

        Row row = newDevice(instanceId, DeviceType.DISK, name);
        row.set(InstanceDeviceModel.SIZE_GB, sizeGb);
        this.attach(target, row, name, () -> support.ensureDisk(resolved.spec(), name, sizeGb));
    }

    /**
     * Resize a data disk under quota (the DELTA is what the ledger judges).
     *
     * @throws Violations {@code device_not_found}, {@code disk_quota_reached},
     *         {@code device_resize_failed} -- the latter carrying the daemon's own
     *         refusal verbatim (notably "In use": block volumes resize stopped only)
     */
    public void resizeDisk(int instanceId, @NonNull String name, int sizeGb) {
        Target target = this.target(instanceId);
        Resolved resolved = target.resolved();
        DeviceAttachSupport support = target.support();

        Row row = rowOf(instanceId, name);
        if (row == null || DeviceType.parse(row.get(InstanceDeviceModel.TYPE)) != DeviceType.DISK) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("device_not_found")
                .withArg("device", name));
        }
        Integer before = row.get(InstanceDeviceModel.SIZE_GB);
        row.set(InstanceDeviceModel.SIZE_GB, sizeGb);
        Models.get(InstanceDeviceModel.class).save(row);   // delta reserved/released here

        try {
            if (support.diskSizeGb(resolved.spec(), name) == null) {
                return;   // volume not materialized yet; deploy's reconcile creates it at size
            }
            support.resizeDisk(resolved.spec(), name, sizeGb);
        } catch (Violations refused) {
            revertSize(row, before);
            throw refused;
        } catch (IOException e) {
            revertSize(row, before);
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("device_resize_failed", resolved.row(), e)
                .withArg("device", name));
        }
    }

    /**
     * Attach an extra NIC under quota, isolation ACL enforced and verified.
     *
     * @throws Violations {@code devices_unsupported}, {@code device_exists},
     *         {@code nic_quota_reached}, {@code device_attach_failed}
     */
    public void attachNic(int instanceId, @NonNull String name) {
        Target target = this.target(instanceId);
        Resolved resolved = target.resolved();
        DeviceAttachSupport support = target.support();
        requireAbsentRow(instanceId, name);

        Row row = newDevice(instanceId, DeviceType.NIC, name);
        this.attach(target, row, name, () -> support.ensureNic(resolved.spec(), name));
    }

    /**
     * Attach an operator-published install-media ISO as a CD-ROM device. OPERATOR-ONLY:
     * media provenance is arbitrary bootable code, so a tenant delegate -- CONFIG
     * included -- is refused with the tier's uniform refusal. Charges no quota; the
     * driver owns the boot-order policy (root above media). One ISO sits in one drive: the same one twice is refused.
     *
     * @throws Violations {@code instance_not_permitted}, {@code devices_unsupported},
     *         {@code device_exists}, {@code install_media_in_drive}, {@code device_attach_failed}, plus the model's
     *         name/media invariants
     */
    public void attachCdrom(int instanceId, @NonNull String name, @NonNull String mediaVolume) {
        HohenheimAccess.requireOperatorOperation();
        Target target = this.target(instanceId);
        Resolved resolved = target.resolved();
        DeviceAttachSupport support = target.support();
        requireAbsentRow(instanceId, name);
        for (Row drive : rowsOf(instanceId, DeviceType.CDROM)) {
            if (mediaVolume.equals(drive.get(InstanceDeviceModel.SOURCE_MEDIA))) {
                throw Violations.ofField(InstanceOperations.DRIVE_MEDIA.getName(), mediaVolume,
                    HohenheimMicrocopy.VIOLATIONS.of("install_media_in_drive").withArg("media", mediaVolume)
                        .withArg("drive", String.valueOf((Object) drive.get(InstanceDeviceModel.NAME))));
            }
        }

        Row row = newDevice(instanceId, DeviceType.CDROM, name);
        row.set(InstanceDeviceModel.SOURCE_MEDIA, mediaVolume);
        this.attach(target, row, name, () -> support.ensureCdrom(resolved.spec(), name, mediaVolume));
    }

    /**
     * Put install media in a drive of the machine of its own, named from the device type and the next free number
     * when a drive already holds an ISO (an installer's disc and its driver disc): the record's attach and the
     * put-online machine wizard both land here.
     *
     * @return the device name used
     * @throws Violations as {@link #attachCdrom}
     */
    public @NonNull String attachInstallMedia(int instanceId, @NonNull String mediaVolume) {
        String base = DeviceType.CDROM.token();
        String name = base;
        for (int next = 2; rowOf(instanceId, name) != null; next++) {
            name = base + next;
        }
        this.attachCdrom(instanceId, name, mediaVolume);
        return name;
    }

    /** {@link #give(int, DeviceType, String, String, boolean)} of a device that does not compute. */
    public DeviceType.@NonNull Arrival give(int instanceId, @NonNull DeviceType type, @NonNull String name,
                                            @NonNull String device) {
        return this.give(instanceId, type, name, device, false);
    }

    /**
     * Give a device of the instance's server to it: a graphics card, another card, a USB device or a whole drive
     * named as the server's read prints it, or a device file by its path. OPERATOR-ONLY: it reaches past the app's
     * own boundary into its server. A device held whole has no other holder, and a shared one is held by every app
     * sharing it ({@link DeviceType.Holding}): a device the server keeps, one another app holds in a way this give
     * cannot stand beside, a kind this kind of app cannot hold and a whole card on a server that cannot keep one apart
     * are refused in words naming every holder. A give that reaches the app at once is written to its daemon now; one
     * that waits for its next start, restart or deploy is the row alone, which that start's reconcile, its container's
     * create or its next release writes. An application owns no container, so it is never resolved here.
     *
     * @param device   what the server's read prints for it, or a device file's path
     * @param computes whether a graphics card a container shares also computes
     *                 ({@link InstanceDeviceModel#COMPUTES})
     * @return when the device reaches the app
     * @throws Violations {@code instance_not_permitted}, {@code device_exists}, {@code device_attach_failed}, plus
     *                    the model's invariants
     * @throws DomainRefusal {@code device_refused}, in the words of why
     */
    public DeviceType.@NonNull Arrival give(int instanceId, @NonNull DeviceType type, @NonNull String name,
                                            @NonNull String device, boolean computes) {
        HohenheimAccess.requireOperatorOperation();
        HohenheimAccess.requireOperationCapability(instanceId, DEVICE_CAPABILITY);
        Holder holder = holderOf(instanceId);
        InstanceOperationGuard.requireOperable(holder.row());
        this.instances.leases().requireFence(holder.serverId());
        requireAbsentRow(instanceId, name);
        Row server = Models.get(HostModel.class).findById(holder.serverId());
        Given given = given(holder, server, type, device.trim(), computes);
        if (server != null && !given.aside().isEmpty()) {
            // A card given whole is left alone by its server from then on, also across its restarts: written, and the
            // server read again, before the row exists, so a refusal leaves nothing given.
            CardsApart.setAside(server, given.aside(), given.setting());
            HostDevices.observe(server);
            // The read just kept is on the stored row, never on the one loaded before it.
            server = Models.get(HostModel.class).findById(holder.serverId());
        }

        Row row = newDevice(instanceId, type, name);
        row.set(InstanceDeviceModel.HOST_DEVICE, given.identity());
        row.set(InstanceDeviceModel.COMPUTES, computes);
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        if (HostDevices.waitsForRestart(reading, given.identity())) {
            // Until its server restarted, the app runs as before: the row alone, which the start after it writes.
            Models.get(InstanceDeviceModel.class).save(row);
            return DeviceType.Arrival.AFTER_SERVER_RESTART;
        }
        DeviceType.Arrival arrival = type.arrives(given.holder());
        if (arrival != DeviceType.Arrival.AT_ONCE && arrival != DeviceType.Arrival.NEXT_START) {
            // It reaches the app at its next restart or deploy, whose container's create writes it.
            Models.get(InstanceDeviceModel.class).save(row);
            return arrival;
        }
        Resolved resolved = this.instances.resolve(instanceId);
        // A virtual machine that is not running takes a card at once too: only a running one waits for its start.
        boolean now = arrival == DeviceType.Arrival.AT_ONCE
            || resolved.liveStatus().state() != ContainerState.RUNNING;
        if (!now || !(resolved.runtime() instanceof DeviceAttachSupport support)) {
            // It reaches the app at its next start, whose reconcile writes it.
            Models.get(InstanceDeviceModel.class).save(row);
            return arrival;
        }
        this.attach(new Target(resolved, support), row, name,
            () -> support.ensureServerDevice(resolved.spec(), name, given.device()));
        return arrival;
    }

    /**
     * An app as a device of its server is given to it, read without resolving its runtime: an application owns no
     * container to resolve.
     *
     * @param serverId its canonical server
     */
    private record Holder(@NonNull Row row, @NonNull InstanceKindHandler handler, int serverId) {
    }

    /** @return the app {@code instanceId} as a holder of its server's devices */
    private static @NonNull Holder holderOf(int instanceId) {
        Row row = Models.get(InstanceModel.class).findById(instanceId);
        InstanceKindHandler handler = row == null ? null : InstanceKinds.handlerOf(row);
        if (row == null || handler == null) {
            throw Violations.ofField("instance_id", instanceId, HohenheimMicrocopy.VIOLATIONS.of("unknown_instance"));
        }
        return new Holder(row, handler, HostModel.canonicalHostId(row.get(InstanceModel.HOST_ID)));
    }

    /**
     * Sets whether a graphics card the app shares computes: judged as a give judges it, and it reaches the app as the
     * card did, a system container at once, any other with its next restart or deploy.
     *
     * AIDEV-NOTE: a system container's card is written whole again, so a card given before its files had a mode
     * (IncusDeviceLane.SHARED_CARD_MODE) gets it with the door: without it no account inside but root opens the render
     * file computing needs too. Incus then takes the card's files off the running container and puts them back; a
     * program holding one open keeps it (Incus unmounts them detached).
     *
     * @return when it reaches the app
     * @throws Violations {@code device_not_found}, {@code device_attach_failed}
     */
    public DeviceType.@NonNull Arrival setComputes(int instanceId, @NonNull String name, boolean computes) {
        HohenheimAccess.requireOperatorOperation();
        HohenheimAccess.requireOperationCapability(instanceId, DEVICE_CAPABILITY);
        Holder holder = holderOf(instanceId);
        InstanceOperationGuard.requireOperable(holder.row());
        Row row = rowOf(instanceId, name);
        DeviceType type = row == null ? null : DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
        if (row == null || type == null || !type.fromServer()) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("device_not_found")
                .withArg("device", name));
        }
        DeviceHolder kind = holder.handler().deviceHolder();
        if (computes) {
            Row server = Models.get(HostModel.class).findById(holder.serverId());
            HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
            HostDevices.Listed listed = reading == null ? null
                : reading.find(Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), ""));
            requireComputes(holder, kind, type, kind == null ? DeviceType.Holding.NONE : type.holding(kind), listed,
                reading, server == null ? "-" : String.valueOf((Object) server.get(HostModel.NAME)));
        }
        boolean changed = computes != HostDevices.computes(row);
        row.set(InstanceDeviceModel.COMPUTES, computes);
        DeviceType.Arrival arrival = kind == null ? DeviceType.Arrival.NEXT_RESTART : type.arrives(kind);
        if (changed && arrival == DeviceType.Arrival.AT_ONCE) {
            this.instances.leases().requireFence(holder.serverId());
            Resolved resolved = this.instances.resolve(instanceId);
            if (!workloadAbsent(resolved)) {
                try {
                    requireSupport(resolved).ensureServerDevice(resolved.spec(), name, reconciled(resolved, type, row));
                } catch (IOException e) {
                    throw Violations.ofForm(HohenheimViolations.instanceRefusalText("device_attach_failed",
                        resolved.row(), e).withArg("device", name));
                }
            }
        }
        Models.get(InstanceDeviceModel.class).save(row);
        return arrival;
    }

    /**
     * Refuses computing where it is not offered: on any device but a graphics card, on a card held whole, and on a
     * card whose maker's door is
     * not proven ({@link CardCompute}).
     *
     * @throws DomainRefusal {@code device_refused}, in the words of why
     */
    private static void requireComputes(@NonNull Holder holder, @Nullable DeviceHolder kind, @NonNull DeviceType type,
                                        DeviceType.@NonNull Holding holding, HostDevices.@Nullable Listed listed,
                                        HostDevices.@Nullable Reading reading, @NonNull String serverName) {
        String app = String.valueOf((Object) holder.row().get(InstanceModel.NAME));
        if (type != DeviceType.GPU) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_compute_kind").withArg("kind", type.words()));
        }
        if (kind == null || holding != DeviceType.Holding.SHARED) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_compute_not_for").withArg("app", app));
        }
        if (reading == null) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_compute_unread").withArg("server", serverName));
        }
        if (listed == null) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_compute_gone").withArg("server", serverName));
        }
        Microcopy refusal = CardCompute.of(listed, reading, serverName).refusal();
        if (refusal != null) {
            throw refused(refusal);
        }
    }

    /**
     * @return when the device row {@code deviceId} reaches its app, in words, null for a row that is no device of the
     *         server or whose app is gone: once its server has restarted, for a card that waits for that
     */
    public static @Nullable Microcopy arrivalOf(int deviceId) {
        Row row = Models.get(InstanceDeviceModel.class).findById(deviceId);
        DeviceType type = row == null ? null : DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
        if (type == null || !type.fromServer()) {
            return null;
        }
        Row app = Models.get(InstanceModel.class).findById(row.get(InstanceDeviceModel.INSTANCE_ID));
        InstanceKindHandler handler = app == null ? null : InstanceKinds.handlerOf(app);
        DeviceHolder holder = handler == null ? null : handler.deviceHolder();
        if (holder == null) {
            return null;
        }
        Row server = Models.get(HostModel.class).findById(app.get(InstanceModel.HOST_ID));
        if (server != null && HostDevices.waitsForRestart(HostDevices.storedOf(server),
                Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), ""))) {
            return HohenheimMicrocopy.INSTANCE_DEVICE.of("arrives_after_server_restart")
                .withArg("server", String.valueOf((Object) server.get(HostModel.NAME)));
        }
        return type.arrives(holder).words();
    }

    /**
     * A give that passed every check: what the row names, the kind of app it goes to, what a driver writes, and for a
     * card given whole the cards its server leaves alone for it (each address with its ids) and whether the kernel
     * setting that keeps cards apart is written first.
     */
    private record Given(@NonNull String identity, @NonNull DeviceHolder holder, @NonNull GivenDevice device,
                         @NonNull Map<String, String> aside, boolean setting) {
    }

    /** @return the device {@code device} names, checked for this app; refused in words otherwise */
    private static @NonNull Given given(@NonNull Holder app, @Nullable Row server, @NonNull DeviceType type,
                                       @NonNull String device, boolean computes) {
        String appName = String.valueOf((Object) app.row().get(InstanceModel.NAME));
        String serverName = server == null ? "-" : String.valueOf((Object) server.get(HostModel.NAME));
        DeviceHolder holder = app.handler().deviceHolder();
        if (!type.fromServer()) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_not_of_server").withArg("kind", type.words()));
        }
        DeviceType.Holding holding = holder == null ? DeviceType.Holding.NONE : type.holding(holder);
        if (holding == DeviceType.Holding.NONE) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_kind_not_held").withArg("app", appName)
                .withArg("kind", type.words()).withArg("why", holder == null
                    ? HohenheimMicrocopy.INSTANCE_DEVICE.of("holder_none") : holder.words()));
        }
        boolean shared = holding == DeviceType.Holding.SHARED;
        if (computes && type != DeviceType.GPU) {
            requireComputes(app, holder, type, holding, null, null, serverName);
        }
        if (type == DeviceType.DEVICE_FILE) {
            Microcopy invalid = invalidFile(device);
            if (invalid != null) throw refused(invalid);
            return new Given(device, Objects.requireNonNull(holder),
                new GivenDevice(type, List.of(), null, null, null, device, true, List.of()), Map.of(), false);
        }
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        HostDevices.Listed listed = reading == null ? null : reading.find(device);
        if (listed == null || listed.type() != type) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_not_listed").withArg("server", serverName)
                .withArg("kind", type.words()).withArg("device", device));
        }
        // The server's own screen is given up: shared with the containers that use the server's drivers, or whole to a
        // virtual machine, which the server then leaves it to from its next start. Everything else it keeps is kept.
        if (listed.held() != null && listed.held() != HostDevices.ServerHold.SCREEN) {
            throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_held_by_server")
                .withArg("device", listed.modelWords())
                .withArg("why", HostDevices.notWhole(serverName, listed, reading)));
        }
        if (computes) {
            requireComputes(app, holder, type, holding, listed, reading, serverName);
        }
        boolean whole = !shared && (type == DeviceType.GPU || type == DeviceType.CARD);
        if (whole && !reading.wholeCards()) {
            // A machine that could keep it apart with the kernel setting, but does not start through GRUB, says so.
            boolean noGrub = Boolean.FALSE.equals(reading.apart()) && reading.prepared().intel()
                && reading.prepared().offered() && !reading.prepared().grub();
            throw refused(HohenheimMicrocopy.VIOLATIONS.of(noGrub ? "device_whole_no_grub" : "device_whole_not_apart")
                .withArg("device", listed.modelWords()).withArg("server", serverName));
        }
        // A group leaves the server together or not at all: every other card of its group goes with a whole one, and a
        // card of its group held whole elsewhere holds this one too.
        List<String> addresses = new ArrayList<>(listed.addresses());
        Set<String> together = togetherWith(reading, listed);
        if (!shared) {
            reading.mates(listed).forEach(mate -> addresses.addAll(mate.addresses()));
        }
        Microcopy heldBy = refusingHolders(app.serverId(), app.row().get(InstanceModel.ID), together,
            listed.identity(), shared, listed.modelWords(), appName);
        if (heldBy != null) {
            throw refused(heldBy);
        }
        Map<String, String> aside = new LinkedHashMap<>();
        if (whole) {
            for (HostDevices.Listed card : reading.devices()) {
                if (!together.contains(card.identity())) {
                    continue;
                }
                for (String address : card.addresses()) {
                    String ids = card.idsAt(address);
                    if (ids == null) {
                        throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_ids_unknown")
                            .withArg("device", card.modelWords()).withArg("server", serverName));
                    }
                    aside.put(address, ids);
                }
            }
        }
        List<String> doors = computes ? CardCompute.of(listed, reading, serverName).files() : List.of();
        return new Given(listed.identity(), Objects.requireNonNull(holder), givenDevice(type, listed.identity(),
            addresses, listed.path(), shared, doors), aside,
            whole && reading.settable() && !reading.prepared().written());
    }

    /** @return what a driver writes for a row: the identity carries a USB device's ids and a card's first address */
    private static @NonNull GivenDevice givenDevice(@NonNull DeviceType type, @NonNull String identity,
                                                    @NonNull List<String> addresses, @Nullable String path,
                                                    boolean shared, @NonNull List<String> doors) {
        String[] usb = identity.split(":", 4);
        return switch (type) {
            case USB -> new GivenDevice(type, List.of(), usb.length > 1 ? usb[1] : null, usb.length > 2 ? usb[2] : null,
                usb.length > 3 ? usb[3] : null, null, false, doors);
            case GPU, CARD -> new GivenDevice(type, addresses.isEmpty()
                ? List.of(identity.substring(identity.indexOf(':') + 1)) : addresses, null, null, null, null, shared,
                doors);
            case DRIVE, DEVICE_FILE -> new GivenDevice(type, List.of(), null, null, null,
                path != null ? path : identity, shared, doors);
            case DISK, NIC, CDROM -> throw new IllegalStateException("a " + type.token() + " is no device of a server");
        };
    }

    /**
     * The device files that are a drive, a part of one or the machine's memory: read as a file, each shows everything
     * on it, Hohenheim's own keys too.
     *
     * AIDEV-NOTE: by name, as nothing asks the server what a typed file is. A drive is given as one
     * ({@link DeviceType#DRIVE}), which refuses those the server keeps. A folder under /dev is a volume group unless
     * it is one of {@link #DEVICE_FOLDERS}.
     */
    private static final Pattern WHOLE_MACHINE = Pattern.compile("(sd|hd|vd|xvd|nvme|mmcblk|md|dm-|loop|zd|zram|ram|nbd"
        + "|rbd|bcache|sg|bsg|sr|cdrom|dvd|fd|st|nst|ublkb|ublkc|dax|mtd|mtdblock|drbd|pmem|mem|kmem"
        + "|kcore|vmcore|port|root|initctl|btrfs-control|mapper|disk|block)([^a-z].*)?"
        + "|(sd|hd|vd|xvd)[a-z]+[0-9]*");

    /** The folders under /dev whose files are no drive. */
    private static final Set<String> DEVICE_FOLDERS = Set.of("dri", "snd", "net", "input", "serial", "bus", "usb",
        "dvb", "v4l", "accel", "infiniband", "nvidia-caps", "vfio", "dma_heap");

    /** @return why the path is no device file an app may be given, null when it may */
    public static @Nullable Microcopy invalidFile(@NonNull String device) {
        if (!device.startsWith("/dev/") || device.contains("..") || device.contains("//") || device.contains("/./")) {
            return HohenheimMicrocopy.VIOLATIONS.of("device_file_path").withArg("path", device);
        }
        String name = device.substring("/dev/".length());
        int folder = name.indexOf('/');
        return WHOLE_MACHINE.matcher(name).matches()
                || (folder >= 0 && !DEVICE_FOLDERS.contains(name.substring(0, folder)))
            ? HohenheimMicrocopy.VIOLATIONS.of("device_file_whole_machine").withArg("path", device) : null;
    }

    /** @return the refusal of a device in {@code words} */
    private static @NonNull DomainRefusal refused(@NonNull Microcopy words) {
        return new DomainRefusal(HohenheimRefusalReason.DEVICE_REFUSED, "device refused", words).asFinalReport();
    }

    /**
     * The device files a container made by Docker is created with: each device file the app holds, and each shared
     * graphics card's own files as its server's read named them, its compute door with them where it computes. A
     * release's container is made with its application's (HostDevices.seen).
     *
     * @return host paths, in the order the rows were given
     */
    public static @NonNull List<String> deviceFilesOf(int instanceId) {
        return seeingBy(instanceId).seen().files();
    }

    /**
     * @return the server's groups owning the device files a container made by Docker is created with, by number: the
     *         extra groups it runs in, so a program running as its own user opens them
     */
    public static @NonNull Set<Integer> deviceGroupsOf(int instanceId) {
        return seeingBy(instanceId).seen().groups().keySet();
    }

    /**
     * What a container of {@code instanceId} made now is given of its server's devices: each device file
     * ({@link #deviceFilesOf}) with the server's group owning it, by number, "" where the server's last read names
     * none. A release records it (ApplicationReleases.DEVICE_FILES), so the records alone tell a card given, taken
     * back or made to compute since it was made.
     *
     * @return sorted by path, empty when it is given none
     */
    public static @NonNull Map<String, String> madeWithOf(int instanceId) {
        Seeing seeing = seeingBy(instanceId);
        return madeWith(seeing.seen(), seeing.reading());
    }

    /**
     * {@link #madeWithOf} of a page of applications, each the owner of its device rows (never a release): their device
     * rows in one read and the servers of those holding any in one more, whatever the number of apps and devices.
     *
     * @return per application id, what a container of it made now is given; an application given none is absent
     */
    public static @NonNull Map<Integer, Map<String, String>> madeWithAmong(@NonNull Collection<Row> applications) {
        Map<Integer, Row> byId = new LinkedHashMap<>();
        for (Row application : applications) {
            Integer id = application.get(InstanceModel.ID);
            if (id != null) byId.put(id, application);
        }
        Map<Integer, List<Row>> given = new LinkedHashMap<>();
        if (!byId.isEmpty()) {
            for (Row row : Models.get(InstanceDeviceModel.class).find()
                    .where(InstanceDeviceModel.INSTANCE_ID.in(List.copyOf(byId.keySet())))
                    .orderBy(InstanceDeviceModel.ID, SortOrder.ASC).all()) {
                given.computeIfAbsent(row.get(InstanceDeviceModel.INSTANCE_ID), id -> new ArrayList<>()).add(row);
            }
        }
        Set<Integer> serverIds = new LinkedHashSet<>();
        given.keySet().forEach(id -> serverIds.add(byId.get(id).get(InstanceModel.HOST_ID)));
        serverIds.remove(null);
        Map<Integer, HostDevices.Reading> readings = new LinkedHashMap<>();
        if (!serverIds.isEmpty()) {
            for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(List.copyOf(serverIds))).all()) {
                readings.put(server.get(HostModel.ID), HostDevices.storedOf(server));
            }
        }
        Map<Integer, Map<String, String>> made = new LinkedHashMap<>();
        given.forEach((id, rows) -> {
            Integer serverId = byId.get(id).get(InstanceModel.HOST_ID);
            HostDevices.Reading reading = serverId == null ? null : readings.get(serverId);
            Map<String, String> files = madeWith(HostDevices.seen(rows, reading), reading);
            if (!files.isEmpty()) made.put(id, files);
        });
        return made;
    }

    /** @return each device file the container is given, sorted by path, with the server's group owning it or "" */
    private static @NonNull Map<String, String> madeWith(HostDevices.@NonNull Seen seen,
                                                         HostDevices.@Nullable Reading reading) {
        Map<String, String> made = new TreeMap<>();
        for (String file : seen.files()) {
            HostDevices.Node node = reading == null ? null : reading.nodes().get(file);
            made.put(file, node == null ? "" : String.valueOf(node.group()));
        }
        return made;
    }

    /**
     * @return the server's groups owning {@code files}, as the last read of the server of {@code instanceId} names
     *         them: what a container made with those files was given to run in
     */
    public static @NonNull Set<Integer> groupsOfFiles(int instanceId, @NonNull Collection<String> files) {
        Set<Integer> groups = new LinkedHashSet<>();
        Row instance = files.isEmpty() ? null : Models.get(InstanceModel.class).findById(instanceId);
        Integer serverId = instance == null ? null : instance.get(InstanceModel.HOST_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        if (reading != null) {
            for (String file : files) {
                HostDevices.Node node = reading.nodes().get(file);
                if (node != null) {
                    groups.add(node.group());
                }
            }
        }
        return groups;
    }

    /** What the container of an instance is given of its server's devices, and the server's read that named them. */
    private record Seeing(HostDevices.@NonNull Seen seen, HostDevices.@Nullable Reading reading) {
    }

    /** @return what the container of {@code instanceId} is given of its server's devices: a release its application's */
    private static @NonNull Seeing seeingBy(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null) {
            return new Seeing(new HostDevices.Seen(List.of(), Map.of()), null);
        }
        int owner = deviceOwnerOf(instance);
        Row app = owner == instanceId ? instance : Models.get(InstanceModel.class).findById(owner);
        List<Row> rows = devicesOf(owner);
        if (app == null || rows.isEmpty()) {
            return new Seeing(new HostDevices.Seen(List.of(), Map.of()), null);
        }
        Integer serverId = app.get(InstanceModel.HOST_ID);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        return new Seeing(HostDevices.seen(rows, reading), reading);
    }

    /**
     * @return the app whose device rows the container of {@code instance} is made with: a release runs its
     *         application's, any other container generated for an app (its database) its own, which are none
     */
    private static int deviceOwnerOf(@NonNull Row instance) {
        int instanceId = instance.get(InstanceModel.ID);
        return ReleaseKind.ID.toString().equals(instance.get(InstanceModel.KIND))
            ? ApplicationReleases.linkOwnerOf(instance) : instanceId;
    }

    /**
     * Refuses the start of an app a device of whose server is gone from it, naming the device and since when; a gone
     * USB device is optional and starts nothing refused. Asked before any start ({@code requireDeployAdmitted}), a
     * release's of its application's devices, which its container is made with.
     *
     * @throws DomainRefusal {@code device_refused}, naming the device
     */
    public static void requirePresent(int instanceId) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        int owner = instance == null ? instanceId : deviceOwnerOf(instance);
        Row server = null;
        HostDevices.Reading reading = null;
        for (Row row : devicesOf(owner)) {
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            String identity = row.get(InstanceDeviceModel.HOST_DEVICE);
            if (type == null || !type.fromServer() || type.optional() || identity == null) {
                continue;
            }
            if (server == null) {
                Row app = Models.get(InstanceModel.class).findById(owner);
                Integer serverId = app == null ? null : app.get(InstanceModel.HOST_ID);
                server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
                reading = server == null ? null : HostDevices.storedOf(server);
            }
            Instant since = reading == null ? null : reading.gone().get(identity);
            if (since != null) {
                Row app = Models.get(InstanceModel.class).findById(owner);
                throw refused(HohenheimMicrocopy.VIOLATIONS.of("device_gone_start").withArg("app",
                        app == null ? "-" : String.valueOf((Object) app.get(InstanceModel.NAME)))
                    .withArg("device", HostDevices.rowWords(row, server, reading)));
            }
        }
    }

    /**
     * The devices of its server each of these apps holds that its running workload has not got yet: one given, or made
     * to compute, after that workload started, to a kind of app that takes it only at a start or restart
     * ({@link DeviceType#arrives}), read in three queries for a page of apps. An application's are no part of it: its
     * releases record theirs (ReleaseInputs.changedInRecords), and a deploy, never a restart, releases them.
     *
     * AIDEV-NOTE: a device taken back leaves no row, so these records cannot tell that the running workload still holds
     * one taken back since it started; its restart makes it as declared all the same (InstanceService.madeOtherwise).
     * A card that waits for its server's restart is said on the Devices tab, never as a restart of the app.
     *
     * @param runtimes per app id, the row whose status speaks for its workload
     * @return per app id with any, the waiting devices' names in the order they were given
     */
    public static @NonNull Map<Integer, List<String>> waitingAmong(@NonNull Map<Integer, Row> runtimes) {
        Map<Integer, List<String>> waiting = new LinkedHashMap<>();
        if (runtimes.isEmpty()) {
            return waiting;
        }
        List<Row> rows = Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.in(List.copyOf(runtimes.keySet())))
            .orderBy(InstanceDeviceModel.ID, SortOrder.ASC).all();
        if (rows.isEmpty()) {
            return waiting;
        }
        Set<Integer> serverIds = new LinkedHashSet<>();
        runtimes.values().forEach(runtime -> serverIds.add(runtime.get(InstanceModel.HOST_ID)));
        serverIds.remove(null);
        Map<Integer, HostDevices.Reading> readings = new LinkedHashMap<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(List.copyOf(serverIds))).all()) {
            readings.put(server.get(HostModel.ID), HostDevices.storedOf(server));
        }
        for (Row row : rows) {
            Integer appId = row.get(InstanceDeviceModel.INSTANCE_ID);
            Row runtime = runtimes.get(appId);
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            InstanceKindHandler kind = runtime == null ? null : InstanceKinds.handlerOf(runtime);
            DeviceHolder holder = kind == null ? null : kind.deviceHolder();
            InstanceStatus status = runtime == null ? null : InstanceStatus.forToken(runtime.get(InstanceModel.STATUS));
            if (type == null || !type.fromServer() || holder == null || holder == DeviceHolder.RELEASES
                    || type.arrives(holder) == DeviceType.Arrival.AT_ONCE || status == null || !status.stoppable()
                    || HostDevices.waitsForRestart(readings.get((Integer) runtime.get(InstanceModel.HOST_ID)),
                        Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), ""))) {
                continue;
            }
            Instant started = runtime.get(InstanceModel.STARTED_AT);
            Instant changed = Objects.requireNonNullElse(row.get(InstanceDeviceModel.UPDATED_AT),
                row.get(InstanceDeviceModel.CREATED_AT));
            if (started != null && changed != null && changed.isAfter(started)) {
                waiting.computeIfAbsent(appId, id -> new ArrayList<>()).add(row.get(InstanceDeviceModel.NAME));
            }
        }
        return waiting;
    }

    /**
     * @return the words refusing a move of {@code app} to another server while it holds devices of its own, naming
     *         them; null when it holds none
     */
    public static @Nullable Microcopy heldDevicesLoss(@NonNull Row app) {
        HeldDevices held = heldDevices(app);
        return held == null ? null : HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_server_holds_devices")
            .withArg("title", held.title()).withArg("body", held.body());
    }

    /**
     * Why a move refuses an app holding devices of its server, as its move page draws it.
     *
     * @param title that it cannot move while it holds them
     * @param body  which it holds and what to do
     */
    public record HeldDevices(@NonNull Microcopy title, @NonNull Microcopy body) {
    }

    /** @return the devices of its server {@code app} holds, in the move refusal's words; null when it holds none */
    public static @Nullable HeldDevices heldDevices(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        List<Microcopy> held = new ArrayList<>();
        Row server = null;
        HostDevices.Reading reading = null;
        for (Row row : devicesOf(appId)) {
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            if (type == null || !type.fromServer()) {
                continue;
            }
            if (server == null) {
                Integer serverId = app.get(InstanceModel.HOST_ID);
                server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
                reading = server == null ? null : HostDevices.storedOf(server);
            }
            String identity = Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), "");
            HostDevices.Listed listed = reading == null ? null : reading.known(identity);
            held.add(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_held_device")
                .withArg("kind", listed == null ? type.words() : HostDevices.kindWords(listed))
                .withArg("model", listed == null ? Microcopy.literal(identity) : listed.modelWords()));
        }
        if (held.isEmpty()) {
            return null;
        }
        String serverName = server == null ? "-" : String.valueOf((Object) server.get(HostModel.NAME));
        return new HeldDevices(HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_devices_title")
            .withArg("name", String.valueOf((Object) app.get(InstanceModel.NAME))).withArg("server", serverName),
            HohenheimMicrocopy.INSTANCE_MIGRATE.of("move_devices_body").withArg("devices", Microcopy.list(held)));
    }

    /** @return whether the instance has install media in a drive (a cdrom row) */
    public static boolean hasInstallMedia(int instanceId) {
        return withInstallMedia(List.of(instanceId)).contains(instanceId);
    }

    /**
     * Which of these instances hold an install medium in a drive, in ONE read of their drives: what a page of
     * instances asks instead of a read per row.
     *
     * @return the ids, among the asked ones, of the instances whose drive holds a medium
     */
    public static @NonNull Set<Integer> withInstallMedia(@NonNull Collection<Integer> instanceIds) {
        Set<Integer> holding = new HashSet<>();
        if (instanceIds.isEmpty()) {
            return holding;
        }
        for (Row drive : rowsOf(instanceIds, DeviceType.CDROM)) {
            if (holdsMedium(drive)) {
                holding.add(drive.get(InstanceDeviceModel.INSTANCE_ID));
            }
        }
        return holding;
    }

    /** @return the install media (ISO volume names) in the instance's drives, in the order they were attached */
    public static @NonNull List<String> installMediaOf(int instanceId) {
        List<String> media = new ArrayList<>();
        for (Row row : rowsOf(instanceId, DeviceType.CDROM)) {
            if (holdsMedium(row)) {
                media.add(row.get(InstanceDeviceModel.SOURCE_MEDIA));
            }
        }
        return media;
    }

    private static boolean holdsMedium(@NonNull Row drive) {
        String medium = drive.get(InstanceDeviceModel.SOURCE_MEDIA);
        return medium != null && !medium.isBlank();
    }

    /** What a drive's line in an app's read is named after its device name. */
    public static final String DRIVE_LINE = "drive ";

    /** @return per app key, a line per drive holding an ISO, naming it, in one read of their drives */
    public static @NonNull Map<String, List<RecordReadLines.Line>> driveLines(@NonNull List<Row> apps,
                                                                             @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        List<Integer> ids = apps.stream().map(app -> (Integer) app.get(InstanceModel.ID)).filter(Objects::nonNull)
            .toList();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row drive : rowsOf(ids, DeviceType.CDROM)) {
            if (holdsMedium(drive)) {
                Microcopy said = HohenheimMicrocopy.INSTANCE_DEVICE.of("drive_line")
                    .withArg("media", (String) drive.get(InstanceDeviceModel.SOURCE_MEDIA));
                lines.computeIfAbsent(String.valueOf((Object) drive.get(InstanceDeviceModel.INSTANCE_ID)),
                    unused -> new ArrayList<>()).add(new RecordReadLines.Line(
                        DRIVE_LINE + drive.get(InstanceDeviceModel.NAME), access.text(said)));
            }
        }
        return lines;
    }

    /** @return the device names of the instance's extra network interfaces, in the order they were attached */
    public static @NonNull List<String> extraNicsOf(int instanceId) {
        List<String> nics = new ArrayList<>();
        for (Row row : rowsOf(instanceId, DeviceType.NIC)) {
            nics.add(row.get(InstanceDeviceModel.NAME));
        }
        return nics;
    }

    /** @return the instance's data disks, device name to declared size in GB, in the order they were attached */
    public static @NonNull Map<String, Integer> diskSizesOf(int instanceId) {
        Map<String, Integer> disks = new LinkedHashMap<>();
        for (Row row : rowsOf(instanceId, DeviceType.DISK)) {
            Integer size = row.get(InstanceDeviceModel.SIZE_GB);
            disks.put(row.get(InstanceDeviceModel.NAME), size == null ? 1 : size);
        }
        return disks;
    }

    /**
     * Take every install medium out of the machine's drives, each through {@link #detach}: the ISO volumes stay on
     * the host.
     *
     * @throws Violations as {@link #detach}
     */
    public void detachInstallMedia(int instanceId) {
        for (Row drive : rowsOf(instanceId, DeviceType.CDROM)) {
            this.detach(instanceId, drive.get(InstanceDeviceModel.NAME));
        }
    }

    /**
     * Record the data disks a backup carries, BEFORE anything lands at the daemon: the quota judges each at its
     * captured size first, and a restore that fails after the import is cleaned up by the destroy's own volume
     * walk over these rows.
     *
     * @param sizesGb device name to declared size, in the backup's order
     */
    static void recordRestoredDisks(int instanceId, @NonNull Map<String, Integer> sizesGb) {
        sizesGb.forEach((name, sizeGb) -> {
            Row row = newDevice(instanceId, DeviceType.DISK, name);
            row.set(InstanceDeviceModel.SIZE_GB, sizeGb);
            Models.get(InstanceDeviceModel.class).save(row);
        });
    }

    /**
     * Record the devices an import brought in its definition: the daemon already holds each NIC and drive, so only
     * the row is written, and the deploy's reconcile finds it in place. A data disk already has its row when the
     * backup carried it ({@link #recordRestoredDisks}); one without refuses the whole restore before any row is
     * written, because nothing carried its volume and the imported device still names the SOURCE's disk.
     *
     * @param devices the modelled devices as the driver read them off the imported workload
     * @throws IOException naming a data disk the backup did not carry
     */
    static void recordImportedDevices(int instanceId, @NonNull List<NativeSnapshotSupport.ImportedDevice> devices)
            throws IOException {
        List<Row> rows = new ArrayList<>();
        for (NativeSnapshotSupport.ImportedDevice device : devices) {
            // A device of the server has one holder: the copy, or the app restored as new, starts without it.
            if (!device.type().keptByCopy()) {
                continue;
            }
            Row row = newDevice(instanceId, device.type(), device.name());
            switch (device.type()) {
                case CDROM -> row.set(InstanceDeviceModel.SOURCE_MEDIA, device.source());
                case GPU, CARD, USB, DRIVE, DEVICE_FILE -> row.set(InstanceDeviceModel.HOST_DEVICE, device.source());
                case NIC -> {
                }
                case DISK -> {
                    Row restored = rowOf(instanceId, device.name());
                    if (restored == null
                            || DeviceType.parse(restored.get(InstanceDeviceModel.TYPE)) != DeviceType.DISK) {
                        throw new IOException("The backup's machine carries data disk '" + device.name()
                            + "' on volume '" + device.source() + "', which this backup does not carry (it was"
                            + " written before backups captured data disks); take a new backup, which carries it,"
                            + " or copy the disk's data another way");
                    }
                    continue;
                }
            }
            rows.add(row);
        }
        rows.forEach(row -> Models.get(InstanceDeviceModel.class).save(row));
    }

    /** The instance's rows of one device type, oldest first. */
    private static @NonNull List<Row> rowsOf(int instanceId, @NonNull DeviceType type) {
        return rowsOf(List.of(instanceId), type);
    }

    /** THE read of device rows: these instances' rows of one device type, oldest first, in one query. */
    private static @NonNull List<Row> rowsOf(@NonNull Collection<Integer> instanceIds, @NonNull DeviceType type) {
        return Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.in(instanceIds))
            .where(InstanceDeviceModel.TYPE.eq(type.token()))
            .orderBy(InstanceDeviceModel.ID, SortOrder.ASC).all();
    }

    /**
     * Detach one device: daemon first (device removed, disk volume deleted VERIFIED),
     * row second -- an unreachable daemon keeps the row AND its reservation, because
     * the disk still exists.
     *
     * @throws Violations {@code device_not_found}, {@code device_detach_failed}
     */
    public void detach(int instanceId, @NonNull String name) {
        Row given = rowOf(instanceId, name);
        DeviceType givenType = given == null ? null : DeviceType.parse(given.get(InstanceDeviceModel.TYPE));
        Holder holder = givenType != null && givenType.fromServer() ? holderOf(instanceId) : null;
        if (holder != null && holder.handler().deviceHolder() == DeviceHolder.RELEASES) {
            // An application owns no container: taken back from its row alone, it leaves at its next deploy.
            HohenheimAccess.requireOperatorOperation();
            HohenheimAccess.requireOperationCapability(instanceId, DEVICE_CAPABILITY);
            InstanceOperationGuard.requireOperable(holder.row());
            this.instances.leases().requireFence(holder.serverId());
            Models.get(InstanceDeviceModel.class).delete(given.get(InstanceDeviceModel.ID));
            return;
        }
        // A device of the server taken back from a container Docker made leaves it at its next restart: the row alone.
        Target target = givenType != null && givenType.fromServer() ? this.reach(instanceId) : this.target(instanceId);
        Resolved resolved = target.resolved();
        DeviceAttachSupport support = target.support();

        Row row = rowOf(instanceId, name);
        if (row == null) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("device_not_found")
                .withArg("device", name));
        }
        // Symmetry with attachCdrom: install media is an OPERATOR device end to
        // end, so a CONFIG-holding tenant must not be able to eject it either
        // (mid-install, say). The refusal is the tier's uniform one -- checked
        // AFTER the row load so the funnel stays the authority, not the form.
        // A row whose type is no member stays DETACHABLE (it is what an operator removes
        // when reconcile refuses it), but only by an operator, and no volume is deleted
        // for it: there is no member to say it owns one.
        DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
        if (type == DeviceType.DISK) {
            InstancePurges.requireNotHeldForBorg(resolved.row(), DISKS_WHILE_SENDING);
        }
        if (type == null || type.operatorOnly()) {
            HohenheimAccess.requireOperatorOperation();
        }
        try {
            if (support != null) {
                support.removeDevice(resolved.spec(), name, type != null && type.ownsVolume());
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("device_detach_failed", resolved.row(), e)
                .withArg("device", name));
        }
        // A card given whole goes back on the server's list before the row goes: refused, the row stays given.
        if (type == DeviceType.GPU || type == DeviceType.CARD) {
            releaseCards(resolved.serverId(), List.of((Integer) row.get(InstanceDeviceModel.ID)));
        }
        // Hard delete: the remove-hook pairing releases the reservation.
        Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID));
    }

    /** The device rows of one instance (admin surfaces, reconcile, tests). */
    public @NonNull List<Row> rowsFor(int instanceId) {
        return devicesOf(instanceId);
    }

    /** @return every device row of the instance */
    static @NonNull List<Row> devicesOf(int instanceId) {
        return Models.get(InstanceDeviceModel.class).findAll(InstanceDeviceModel.INSTANCE_ID, instanceId);
    }

    /**
     * Deploy-time reconcile: ensure every desired device row exists at the daemon
     * (idempotent per the capability contract), so a wipe-and-recreate deploy comes
     * back with its disks and NICs. Called between create and start.
     *
     * @throws IOException when the daemon refuses; the deploy's own failure lane
     *         handles it
     * @throws Violations {@code devices_unsupported} when rows exist on a driver
     *         without the capability; {@code device_type_unknown} for a row whose type
     *         is no {@link DeviceType} member
     */
    void reconcile(@NonNull Resolved resolved, int instanceId) throws IOException {
        List<Row> rows = rowsFor(instanceId);
        if (rows.isEmpty()) {
            return;
        }
        DeviceAttachSupport support = resolved.runtime() instanceof DeviceAttachSupport attaches ? attaches : null;
        for (Row row : rows) {
            String name = row.get(InstanceDeviceModel.NAME);
            DeviceType type = DeviceType.require(row.get(InstanceDeviceModel.TYPE));
            if (support == null) {
                // A container Docker makes is made with the server's devices it holds (InstanceSpec.deviceFiles).
                if (type.fromServer()) {
                    continue;
                }
                throw unsupported(resolved);
            }
            // Exhaustive over the vocabulary, and a token that is no member REFUSES the
            // deploy by name: the old else-branch ensured a NIC for anything it did not
            // recognize, so a mistyped row came back as a network interface.
            DaemonStep ensure = switch (type) {
                case DISK -> () -> {
                    Integer size = row.get(InstanceDeviceModel.SIZE_GB);
                    support.ensureDisk(resolved.spec(), name, size == null ? 1 : size);
                };
                case NIC -> () -> support.ensureNic(resolved.spec(), name);
                case CDROM -> () -> {
                    String media = row.get(InstanceDeviceModel.SOURCE_MEDIA);
                    support.ensureCdrom(resolved.spec(), name, media == null ? "" : media);
                };
                case GPU, CARD, USB, DRIVE, DEVICE_FILE -> waitsForItsServer(resolved, type, row) ? () -> { }
                    : () -> support.ensureServerDevice(resolved.spec(), name,
                        reconciled(resolved, type, row));
            };
            ensure.run();
        }
    }

    /** How long a restore's device check may take: its reads and writes are asked again within it. */
    public static final Duration CONVERGE_WITHIN = Duration.ofSeconds(20);

    /** The waits between a device check's attempts. */
    private static final Backoff CONVERGE_PACE = Backoff.exponential(Duration.ofMillis(250), 2, Duration.ofSeconds(4));

    /**
     * Takes off the devices of a definition a native snapshot's restore put back in place that the record's rows do
     * not name, once, after the daemon's restore and before its window starts it again: every device a row could
     * name, exactly as a deploy writes it, that no row names (a card's further functions with it, a volume behind it
     * kept), each said as it goes. It writes no device: a row the snapshot lacked is written by the redeploy's own
     * {@link #reconcile}, as on origin. Reads and removals are asked again within {@link #CONVERGE_WITHIN}; any
     * failure of the check is doubt, never the restore's: it says which devices it could not take off, or that it
     * could not check them, and that restoring the snapshot again checks them again.
     *
     * AIDEV-NOTE: after a restore the RECORD decides which devices a guest holds (lambik 2026-12-09): Incus keeps a
     * snapshot's devices and its restore replaces the whole definition, so a graphics card taken back since came back
     * with no row and QEMU died on it at every start. So a device of a kind a row names that was made by hand on the
     * guest (no row) is taken off by a restore too, and said. Only a restore does that: a deploy and a start are
     * origin's and keep a device they do not know. Nothing of a check that could not finish is remembered.
     * Hohenheim's own doubt (an unreadable definition, a refused removal, any other failure of the check) never keeps
     * the guest stopped; only knowledge does: a device still on the definition that another app's row holds now by the
     * give-time holder rule ({@link #holdersAgainst}). Its words point at restoring the snapshot again, which
     * checks again; a plain Start of that guest later is origin's start, which checks nothing.
     *
     * AIDEV-NOTE: a device carrying a row's name is left exactly as the restore brought it, whatever its shape (an
     * older data disk without a pool): the redeploy's own reconcile treats it as origin does, never this check.
     *
     * @param say told each device taken off and what a check left unfinished, as they happen
     * @return whether the window may start the workload again: false only for a device another app's row holds now
     */
    static boolean checkRestored(@NonNull Resolved resolved, @NonNull NativeSnapshotSupport restored,
                                 @NonNull String snapshot, @NonNull Consumer<Microcopy> say) {
        String app = String.valueOf((Object) resolved.row().get(InstanceModel.NAME));
        List<NativeSnapshotSupport.HeldDevice> lastStale = new ArrayList<>();
        try {
            Retry.of(CONVERGE_PACE, Integer.MAX_VALUE).within(CONVERGE_WITHIN)
                .judgedBy(failure -> failure instanceof IOException io && !RootDiskSizeSupport.interrupted(io)
                    && !(failure instanceof Unchangeable) && Pace.heldClaim() == null
                    ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
                .run(() -> {
                    checkOnce(resolved, restored, snapshot, say, lastStale);
                    return null;
                });
            return true;
        } catch (IOException | RuntimeException unfinished) {
            if (unfinished instanceof IOException io && RootDiskSizeSupport.interrupted(io)) {
                Thread.currentThread().interrupt();
            }
            Blast.log("DEVICES: the devices", app, "holds after the restore of snapshot", snapshot,
                "could not be checked against its rows -", unfinished.getMessage());
            Map<String, String> holders = heldElsewhere(resolved, lastStale);
            if (lastStale.isEmpty()) {
                say.accept(HohenheimMicrocopy.INSTANCE.of("restore_device_check_unfinished")
                    .withArg("snapshot", snapshot).withArg("app", app));
            }
            for (NativeSnapshotSupport.HeldDevice held : lastStale) {
                NativeSnapshotSupport.ImportedDevice device = held.device();
                String other = holders.get(device.name());
                Microcopy words = other != null
                    ? HohenheimMicrocopy.INSTANCE.of("restore_device_held_elsewhere").withArg("other", other)
                    : HohenheimMicrocopy.INSTANCE.of("restore_device_not_taken_off");
                say.accept(words.withArg("snapshot", snapshot).withArg("app", app)
                    .withArg("device", device.name()).withArg("kind", device.type().words()));
            }
            return holders.isEmpty();
        }
    }

    /** A check no attempt can finish: the runtime cannot change devices. */
    private static final class Unchangeable extends IOException {
        Unchangeable(@NonNull String message) {
            super(message);
        }
    }

    /** One attempt of {@link #checkRestored}; {@code stale} keeps what the last read found without a row. */
    private static void checkOnce(@NonNull Resolved resolved, @NonNull NativeSnapshotSupport restored,
                                  @NonNull String snapshot, @NonNull Consumer<Microcopy> say,
                                  @NonNull List<NativeSnapshotSupport.HeldDevice> stale) throws IOException {
        String app = String.valueOf((Object) resolved.row().get(InstanceModel.NAME));
        Set<String> named = new HashSet<>();
        devicesOf(resolved.row().get(InstanceModel.ID)).forEach(row -> named.add(row.get(InstanceDeviceModel.NAME)));
        Map<String, NativeSnapshotSupport.HeldDevice> read = restored.rowDevices(resolved.spec());
        stale.clear();
        read.forEach((name, held) -> {
            if (!named.contains(name)) {
                stale.add(held);
            }
        });
        if (stale.isEmpty()) {
            return;
        }
        if (!(resolved.runtime() instanceof DeviceAttachSupport support)) {
            throw new Unchangeable("The runtime of '" + resolved.spec().handle() + "' cannot change the devices"
                + " its restore brought back");
        }
        for (NativeSnapshotSupport.HeldDevice held : List.copyOf(stale)) {
            NativeSnapshotSupport.ImportedDevice device = held.device();
            // Taken off the definition only: a volume behind it is the app's data, never deleted by a restore.
            support.removeDevice(resolved.spec(), device.name(), false);
            stale.remove(held);
            say.accept(HohenheimMicrocopy.INSTANCE.of("restore_device_taken_off")
                .withArg("snapshot", snapshot).withArg("app", app).withArg("kind", device.type().words())
                .withArg("device", device.name()));
        }
    }

    /**
     * @return by device name, the app that holds now, by its row, a device of the server the definition still holds
     *         without a row, where a give of it to this app would be refused ({@link #holdersAgainst}); empty where
     *         that cannot be read, which is doubt
     */
    private static @NonNull Map<String, String> heldElsewhere(@NonNull Resolved resolved,
                                                              @NonNull List<NativeSnapshotSupport.HeldDevice> stale) {
        Map<String, String> holders = new LinkedHashMap<>();
        DeviceHolder holder = resolved.handler().deviceHolder();
        if (holder == null || stale.stream().noneMatch(held -> held.device().type().fromServer())) {
            return holders;
        }
        try {
            Row server = Models.get(HostModel.class).findById(resolved.serverId());
            HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
            int appId = resolved.row().get(InstanceModel.ID);
            for (NativeSnapshotSupport.HeldDevice held : stale) {
                DeviceType type = held.device().type();
                // A device the read never listed could not have been given since; a device file is given to any.
                HostDevices.Listed listed = reading == null || type == DeviceType.DEVICE_FILE ? null
                    : listedOf(reading, held);
                if (listed == null || type.holding(holder) == DeviceType.Holding.NONE) {
                    continue;
                }
                Against against = holdersAgainst(resolved.serverId(), appId, togetherWith(reading, listed),
                    listed.identity(), type.holding(holder) == DeviceType.Holding.SHARED);
                if (against != null) {
                    holders.put(held.device().name(), String.join(", ", against.holders()));
                }
            }
        } catch (RuntimeException unread) {
            Blast.log("DEVICES: who holds the devices", resolved.spec().handle(), "still holds could not be read -",
                unread.getMessage());
            holders.clear();
        }
        return holders;
    }

    /**
     * @return the device of the server, as the read lists it now or an earlier read listed it, whose identity, card
     *         address or path a device of the definition holds as {@link HostDevices} keys it; null for none
     */
    private static HostDevices.@Nullable Listed listedOf(HostDevices.@NonNull Reading reading,
                                                         NativeSnapshotSupport.@NonNull HeldDevice held) {
        DeviceType type = held.device().type();
        List<HostDevices.Listed> known = new ArrayList<>(reading.devices());
        known.addAll(reading.lost());
        for (HostDevices.Listed listed : known) {
            if (listed.type() != type) {
                continue;
            }
            boolean holds = switch (type) {
                case GPU, CARD -> listed.addresses().stream().anyMatch(held.holds()::contains);
                case USB -> held.holds().contains(listed.identity());
                case DRIVE, DEVICE_FILE -> listed.path() != null && held.holds().contains(listed.path());
                case DISK, NIC, CDROM -> false;
            };
            if (holds) {
                return listed;
            }
        }
        return null;
    }

    /** @return the identities a group leaves its server with: the device's own and each mate's */
    private static @NonNull Set<String> togetherWith(HostDevices.@NonNull Reading reading,
                                                     HostDevices.@NonNull Listed listed) {
        Set<String> together = new HashSet<>(List.of(listed.identity()));
        reading.mates(listed).forEach(mate -> together.add(mate.identity()));
        return together;
    }

    /**
     * The apps whose rows refuse a give, and why.
     *
     * @param holders their names, every one ({@code -} for one gone)
     * @param twice   whether the app itself holds the very device already
     * @param whole   whether one of them holds it whole; else they share it and this app would hold it whole
     */
    private record Against(@NonNull List<String> holders, boolean twice, boolean whole) {
    }

    /**
     * THE holder rule of a device of a server ({@link DeviceType.Holding}): a whole holding has no other holder beside
     * it, any number share one, and one app holds a device once. Every holder that refuses is named.
     *
     * @param together the identities of the device and its group's mates
     * @param identity the device's own identity
     * @param shared   whether this app would hold it shared
     * @return who refuses it, null where it may be given
     */
    private static @Nullable Against holdersAgainst(int serverId, int appId, @NonNull Set<String> together,
                                                    @NonNull String identity, boolean shared) {
        List<String> whole = new ArrayList<>();
        List<String> sharing = new ArrayList<>();
        for (Row other : HostDevices.givenRowsOn(List.of(serverId))) {
            Object named = other.get(InstanceDeviceModel.HOST_DEVICE);
            if (!together.contains(named)) {
                continue;
            }
            Row holderApp = Models.get(InstanceModel.class).findById(other.get(InstanceDeviceModel.INSTANCE_ID));
            InstanceKindHandler handler = holderApp == null ? null : InstanceKinds.handlerOf(holderApp);
            DeviceHolder otherHolder = handler == null ? null : handler.deviceHolder();
            DeviceType otherType = DeviceType.parse(other.get(InstanceDeviceModel.TYPE));
            // A holder or a type this build does not know holds whole: unknown fails closed.
            boolean otherShared = otherHolder != null && otherType != null
                && otherType.holding(otherHolder) == DeviceType.Holding.SHARED;
            String name = holderApp == null ? "-" : String.valueOf((Object) holderApp.get(InstanceModel.NAME));
            if (appId == other.get(InstanceDeviceModel.INSTANCE_ID) && identity.equals(named)) {
                return new Against(List.of(name), true, false);
            }
            if (!otherShared) {
                whole.add(name);
            } else if (!shared) {
                sharing.add(name);
            }
        }
        return !whole.isEmpty() ? new Against(whole, false, true)
            : !sharing.isEmpty() ? new Against(sharing, false, false) : null;
    }

    /** @return the words refusing a give of {@code device} to {@code app} for its holders, null where none refuses */
    private static @Nullable Microcopy refusingHolders(int serverId, int appId, @NonNull Set<String> together,
                                                       @NonNull String identity, boolean shared,
                                                       @NonNull Microcopy device, @NonNull String app) {
        Against against = holdersAgainst(serverId, appId, together, identity, shared);
        if (against == null) {
            return null;
        }
        List<Microcopy> names = against.holders().stream().map(Microcopy::literal).toList();
        return against.twice()
            ? HohenheimMicrocopy.VIOLATIONS.of("device_given_twice").withArg("app", app).withArg("device", device)
            : HohenheimMicrocopy.VIOLATIONS.of(against.whole() ? "device_held_by_app" : "device_shared_by_apps")
                .withArg("device", device).withArg("holder", Microcopy.list(names));
    }

    /**
     * @return what a driver writes for a given row at a start: as the server's read lists the device now, else as the
     *         row names it (a USB device unplugged is written by its ids, optional); for a card that computes the door
     *         to that with it, where that read lists it
     */
    private static @NonNull GivenDevice reconciled(@NonNull Resolved resolved, @NonNull DeviceType type,
                                                   @NonNull Row row) {
        String identity = Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), "");
        DeviceHolder holder = resolved.handler().deviceHolder();
        boolean shared = holder != null && type.holding(holder) == DeviceType.Holding.SHARED;
        Row server = Models.get(HostModel.class).findById(resolved.serverId());
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        HostDevices.Listed listed = reading == null ? null : reading.find(identity);
        List<String> addresses = new ArrayList<>(listed == null ? List.of() : listed.addresses());
        if (listed != null && !shared) {
            reading.mates(listed).forEach(mate -> addresses.addAll(mate.addresses()));
        }
        List<String> doors = listed == null || !HostDevices.computes(row) ? List.of()
            : CardCompute.of(listed, reading, "-").files();
        return givenDevice(type, identity, addresses, listed == null ? null : listed.path(), shared, doors);
    }

    /**
     * @return whether the row is a card its server leaves alone only from its next start: until then the app starts
     *         without it, as it ran before it was given
     */
    private static boolean waitsForItsServer(@NonNull Resolved resolved, @NonNull DeviceType type, @NonNull Row row) {
        if (type != DeviceType.GPU && type != DeviceType.CARD) {
            return false;
        }
        Row server = Models.get(HostModel.class).findById(resolved.serverId());
        return server != null && HostDevices.waitsForRestart(HostDevices.storedOf(server),
            Objects.toString(row.get(InstanceDeviceModel.HOST_DEVICE), ""));
    }

    /**
     * Takes off the server's list of cards it leaves alone every card no other given row holds any more, once
     * {@code without} no longer holds its own: its own driver takes it again at the server's next start.
     *
     * @param without the device row that is being taken back or forgotten
     * @throws DomainRefusal {@code device_refused}, in the helper's words, when the server cannot be told
     */
    private static void releaseCards(int serverId, @NonNull Collection<Integer> without) {
        Row server = Models.get(HostModel.class).findById(serverId);
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        if (reading == null || reading.prepared().aside().isEmpty()) {
            return;
        }
        Set<String> held = new HashSet<>();
        for (Row other : HostDevices.givenRowsOn(List.of(serverId))) {
            DeviceType otherType = DeviceType.parse(other.get(InstanceDeviceModel.TYPE));
            HostDevices.Listed listed = reading.find(Objects.toString(other.get(InstanceDeviceModel.HOST_DEVICE), ""));
            if (without.contains((Integer) other.get(InstanceDeviceModel.ID)) || listed == null
                    || otherType != DeviceType.GPU && otherType != DeviceType.CARD) {
                continue;
            }
            held.addAll(listed.addresses());
            reading.mates(listed).forEach(mate -> held.addAll(mate.addresses()));
        }
        CardsApart.release(server, reading, held);
    }

    /** One daemon call a device operation makes. */
    @FunctionalInterface
    private interface DaemonStep {
        void run() throws IOException;
    }

    /**
     * Destroy-time cleanup: delete the backing volumes at the daemon (VERIFIED; the
     * workload itself is already gone, its devices with it) and hard-delete the rows,
     * releasing every reservation. Explicit because destroy soft-deletes the instance
     * and remove hooks never fire there (the GameDomains.deleteForInstance shape).
     *
     * @throws IOException when a volume could not be confirmed gone -- the destroy
     *         refuses and the operator retries
     */
    void destroyCleanup(@NonNull Resolved resolved, int instanceId) throws IOException {
        if (rowsFor(instanceId).isEmpty()) {
            return;
        }
        deleteVolumesOn(resolved.runtime(), resolved);
        List<Integer> forgotten = new ArrayList<>();
        rowsFor(instanceId).forEach(row -> forgotten.add(row.get(InstanceDeviceModel.ID)));
        forgetRows(instanceId);
        try {
            releaseCards(resolved.serverId(), forgotten);
        } catch (DomainRefusal unreleased) {
            // The app is gone either way: a card its server still leaves alone says so on the server's page.
            Blast.log("INSTANCE: the cards instance", instanceId, "held stay set aside on its server -",
                unreleased.getMessage());
        }
    }

    /**
     * Hard-delete the record's device rows, releasing every reservation, and nothing at the daemon: the destroy of a
     * copy that never landed, whose take-back removed what it made (LandingJournal).
     */
    void forgetRows(int instanceId) {
        List<Row> rows = rowsFor(instanceId);
        for (Row row : rows) {
            Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID));
        }
        if (!rows.isEmpty()) {
            Blast.log("INSTANCE: removed", rows.size(), "device row(s) of instance", instanceId,
                "- reservations released");
        }
    }

    /**
     * Delete, on {@code runtime}'s daemon, the backing volume of every device row of {@code resolved}'s record that
     * owns one, each verified removed-or-absent; a runtime without device support holds none.
     *
     * AIDEV-NOTE: the runtime is a parameter because a migration holds the record's volumes on TWO daemons under the
     * same names: the destroy path passes the record's own host, a migration the copy it is taking back.
     *
     * @throws IOException when a volume could not be confirmed gone
     */
    static void deleteVolumesOn(@NonNull InstanceRuntime runtime, @NonNull Resolved resolved) throws IOException {
        if (!(runtime instanceof DeviceAttachSupport support)) {
            return;
        }
        List<String> diskNames = new ArrayList<>();
        for (Row row : devicesOf(resolved.row().get(InstanceModel.ID))) {
            // An unknown token owns no volume we can name.
            DeviceType type = DeviceType.parse(row.get(InstanceDeviceModel.TYPE));
            if (type != null && type.ownsVolume()) {
                diskNames.add(row.get(InstanceDeviceModel.NAME));
            }
        }
        if (!diskNames.isEmpty()) {
            support.deleteVolumes(resolved.spec(), diskNames);
        }
    }

    // -- plumbing -------------------------------------------------------------

    private static @Nullable Row rowOf(int instanceId, @NonNull String name) {
        return Models.get(InstanceDeviceModel.class).find()
            .where(InstanceDeviceModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceDeviceModel.NAME.eq(name))
            .first();
    }

    public static void requireAbsentRow(int instanceId, @NonNull String name) {
        if (rowOf(instanceId, name) != null) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("device_exists")
                .withArg("device", name));
        }
    }

    private static @NonNull DeviceAttachSupport requireSupport(@NonNull Resolved resolved) {
        if (resolved.runtime() instanceof DeviceAttachSupport support) {
            return support;
        }
        throw unsupported(resolved);
    }

    /** @return the refusal of a device operation on a runtime that attaches none */
    private static @NonNull Violations unsupported(@NonNull Resolved resolved) {
        return HohenheimViolations.instanceRefusal("devices_unsupported", resolved.row(), null);
    }

    private static boolean workloadAbsent(@NonNull Resolved resolved) {
        return resolved.liveStatus().state()
            == ContainerState.ABSENT;
    }

    private static void revertSize(@NonNull Row row, @Nullable Integer before) {
        row.set(InstanceDeviceModel.SIZE_GB, before);
        Models.get(InstanceDeviceModel.class).save(row);
    }

    /**
     * The resolved instance and its device support, once every check a device operation makes first passed; no
     * support for a runtime that is made with its devices (Docker), whose given rows alone change.
     */
    private record Target(@NonNull Resolved resolved, @Nullable DeviceAttachSupport support) {}

    /**
     * The checks every device operation makes first: config on the instance, an operable record, a runtime that
     * attaches devices, and this controller's fence on its host.
     */
    private @NonNull Target target(int instanceId) {
        HohenheimAccess.requireOperationCapability(instanceId, DEVICE_CAPABILITY);
        Resolved resolved = this.instances.resolve(instanceId);
        InstanceOperationGuard.requireOperable(resolved.row());
        DeviceAttachSupport support = requireSupport(resolved);
        this.instances.leases().requireFence(resolved.serverId());
        return new Target(resolved, support);
    }

    /** {@link #target} for a device of the server, whose runtime may be one made with its devices. */
    private @NonNull Target reach(int instanceId) {
        HohenheimAccess.requireOperationCapability(instanceId, DEVICE_CAPABILITY);
        Resolved resolved = this.instances.resolve(instanceId);
        InstanceOperationGuard.requireOperable(resolved.row());
        this.instances.leases().requireFence(resolved.serverId());
        return new Target(resolved, resolved.runtime() instanceof DeviceAttachSupport support ? support : null);
    }

    private static @NonNull Row newDevice(int instanceId, @NonNull DeviceType type, @NonNull String name) {
        Row row = Models.get(InstanceDeviceModel.class).createEmptyRow();
        row.set(InstanceDeviceModel.INSTANCE_ID, instanceId);
        row.set(InstanceDeviceModel.TYPE, type.token());
        row.set(InstanceDeviceModel.NAME, name);
        return row;
    }

    /**
     * Records a new device, then puts it on a running workload.
     *
     * AIDEV-NOTE: the quota reservation fires on the row write (beforeWrite, adjacent to the write), so a full bucket
     * refuses before any daemon contact; a workload that is not there keeps the desired state for deploy's reconcile;
     * a daemon that does not carry the device takes the row, and with it the reservation, back out of the ledger.
     */
    private void attach(@NonNull Target target, @NonNull Row row, @NonNull String name,
                        @NonNull DaemonStep daemon) {
        Models.get(InstanceDeviceModel.class).save(row);
        if (workloadAbsent(target.resolved())) {
            return;
        }
        try {
            daemon.run();
        } catch (Violations refused) {
            // The pool's own refusal (no room, an unknown pool) is said in its words, and the row goes as on a failure.
            Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID));
            throw refused;
        } catch (IOException e) {
            Models.get(InstanceDeviceModel.class).delete(row.get(InstanceDeviceModel.ID));
            throw Violations.ofForm(HohenheimViolations.instanceRefusalText("device_attach_failed",
                    target.resolved().row(), e)
                .withArg("device", name));
        }
    }
}
