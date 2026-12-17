package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * THE vocabulary of an instance device row's {@code type}, with what each member charges
 * and how the daemon treats it as facts on the member: the app's own disks, network cards and install media, and
 * the devices of the server given to an app ({@link #fromServer}).
 *
 * AIDEV-NOTE: the stored tokens stay the {@link InstanceDeviceModel} constants (the
 * column's declared enum values), and {@code DeviceTypeVocabularyDriftTest} binds the two
 * sets. Every reader that used to spell {@code TYPE_DISK.equals(...) ? ... : nic} read an
 * unknown token as a NIC: reconcile ensured a NIC for it, the quota's delete released a
 * NIC slot nobody had charged. A reader now switches exhaustively over a member, and a
 * token that is no member is refused by {@link #require}.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum DeviceType {

    /** An extra block device backed by a daemon volume, charged in gigabytes. */
    DISK(InstanceDeviceModel.TYPE_DISK, QuotaCharge.DISK_GIGABYTES, true, false, false,
        List.of(DeviceDetail.SIZE_GB)),

    /** An extra network interface, charged one NIC slot. */
    NIC(InstanceDeviceModel.TYPE_NIC, QuotaCharge.NIC_SLOT, false, false, false, List.of()),

    /** Operator-published install media; charges nothing and owns no volume. Attached through its own action. */
    CDROM(InstanceDeviceModel.TYPE_CDROM, QuotaCharge.NONE, false, true, true, List.of(DeviceDetail.SOURCE_MEDIA)),

    /**
     * The server's graphics card with every function of its slot (its sound output): whole, or shared; shared with a
     * container Docker makes, it may also compute ({@link DeviceDetail#COMPUTES}).
     */
    GPU(InstanceDeviceModel.TYPE_GPU, QuotaCharge.NONE, false, true, false,
        List.of(DeviceDetail.HOST_DEVICE, DeviceDetail.COMPUTES)),

    /** Any other card of the server (a disk controller, a network card): whole, to a virtual machine. */
    CARD(InstanceDeviceModel.TYPE_CARD, QuotaCharge.NONE, false, true, false, List.of(DeviceDetail.HOST_DEVICE)),

    /** A USB device of the server, known by its maker, product and serial, never its port. */
    USB(InstanceDeviceModel.TYPE_USB, QuotaCharge.NONE, false, true, false, List.of(DeviceDetail.HOST_DEVICE)),

    /** A whole drive of the server, given as a block device to a virtual machine. */
    DRIVE(InstanceDeviceModel.TYPE_DRIVE, QuotaCharge.NONE, false, true, false, List.of(DeviceDetail.HOST_DEVICE)),

    /** A device file of the server by its path: the escape for anything else, containers only. */
    DEVICE_FILE(InstanceDeviceModel.TYPE_DEVICE_FILE, QuotaCharge.NONE, false, true, false,
        List.of(DeviceDetail.HOST_DEVICE));

    /**
     * How an app holds a device of a kind: all to itself, beside the server and other apps, or not at all.
     *
     * AIDEV-NOTE: "one holder" is the truth of a WHOLE holding only (GP1, 2026-12-17): a virtual machine's own drivers
     * take a card, a controller, a USB device or a drive from the server's kernel, so nothing else may use it
     * meanwhile; a container uses the server's own driver, and the kernel lets any number of processes and containers
     * open one card's render node at once. So a SHARED holding has as many holders as share it, and a whole one none
     * beside it (InstanceDevices.refusingHolders). A token that is no member holds whole: unknown fails closed.
     */
    public enum Holding {

        /** The app alone: no other app and not the server may use it meanwhile. */
        WHOLE,

        /** Beside the server and every other app sharing it. */
        SHARED,

        /** Not at all: this kind of app cannot hold it. */
        NONE
    }

    /** When a device given to an app reaches it. */
    public enum Arrival {

        /** At once, running or not. */
        AT_ONCE,

        /** At its next start: a running virtual machine takes it only from its firmware on. */
        NEXT_START,

        /** At its next restart: a container is given its devices when it is made. */
        NEXT_RESTART,

        /**
         * Once its server has restarted: a card given whole that its server's own driver holds until then (its own
         * screen's), or that needs the kernel setting written for that start; the app runs as before meanwhile.
         */
        AFTER_SERVER_RESTART,

        /** At its next deploy: an application's next release is made with it, a roll back too. */
        NEXT_DEPLOY;

        /** @return when it reaches the app, in words */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.INSTANCE_DEVICE.of(switch (this) {
                case AT_ONCE -> "arrives_at_once";
                case NEXT_START -> "arrives_next_start";
                case NEXT_RESTART -> "arrives_next_restart";
                case AFTER_SERVER_RESTART -> "arrives_after_restart";
                case NEXT_DEPLOY -> "arrives_next_deploy";
            });
        }

        /** @return where a device given to a running app waits for it, as its Devices tab says it */
        public @NonNull Microcopy waitWords() {
            return HohenheimMicrocopy.INSTANCE_DEVICE.of(switch (this) {
                case AT_ONCE -> "waits_at_once";
                case NEXT_START -> "waits_next_start";
                case NEXT_RESTART -> "waits_next_restart";
                case AFTER_SERVER_RESTART -> "waits_after_restart";
                case NEXT_DEPLOY -> "waits_next_deploy";
            });
        }
    }

    /** The owner-quota bucket a device of a type is charged to. */
    public enum QuotaCharge {

        /** The owner's disk bucket, by the row's size in GB. */
        DISK_GIGABYTES,

        /** The owner's extra-NIC bucket, one slot per row. */
        NIC_SLOT,

        /** Nothing: shared operator state, not tenant capacity. */
        NONE
    }

    private final String token;
    private final QuotaCharge charge;
    private final boolean ownsVolume;
    private final boolean operatorOnly;
    private final boolean ownAttachAction;
    private final List<DeviceDetail> details;

    DeviceType(@NonNull String token, @NonNull QuotaCharge charge, boolean ownsVolume,
               boolean operatorOnly, boolean ownAttachAction, @NonNull List<DeviceDetail> details) {
        this.token = token;
        this.charge = charge;
        this.ownsVolume = ownsVolume;
        this.operatorOnly = operatorOnly;
        this.ownAttachAction = ownAttachAction;
        this.details = details;
    }

    /** @return the stored column value */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the quota bucket a row of this type is charged to */
    public @NonNull QuotaCharge charge() {
        return this.charge;
    }

    /** @return whether the device is backed by a daemon volume that detach and destroy delete */
    public boolean ownsVolume() {
        return this.ownsVolume;
    }

    /** @return whether attaching or detaching it is an operator act no delegation reaches */
    public boolean operatorOnly() {
        return this.operatorOnly;
    }

    /**
     * @return whether a device of this type is attached through its own action (install media: the record's ISO pick
     *         of its host), so the generic device form never offers it
     */
    public boolean ownAttachAction() {
        return this.ownAttachAction;
    }

    /** @return the details a row of this type means; any other detail is no fact about it, never shown for it */
    public @NonNull List<DeviceDetail> details() {
        return this.details;
    }

    /** @return the words that name attaching one device of this type: the heading of its create page */
    public @NonNull Microcopy attachTitle() {
        return switch (this) {
            case DISK -> HohenheimMicrocopy.INSTANCE_DEVICE.of("attach_disk_title");
            case NIC -> HohenheimMicrocopy.INSTANCE_DEVICE.of("attach_nic_title");
            case CDROM -> HohenheimMicrocopy.INSTANCE_DEVICE.of("attach_media_title");
            case GPU, CARD, USB, DRIVE, DEVICE_FILE -> HohenheimMicrocopy.INSTANCE_DEVICE.of("give_device_title");
        };
    }

    /** @return the kind in words, as the device form's type labels it */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.INSTANCE_DEVICE.of(switch (this) {
            case DISK -> "disk";
            case NIC -> "nic";
            case CDROM -> "cdrom";
            case GPU -> "kind_gpu";
            case CARD -> "kind_card";
            case USB -> "kind_usb";
            case DRIVE -> "kind_drive";
            case DEVICE_FILE -> "kind_device_file";
        });
    }

    /** @return whether a row of this type names a device of the app's server, which the server read lists */
    public boolean fromServer() {
        return switch (this) {
            case DISK, NIC, CDROM -> false;
            case GPU, CARD, USB, DRIVE, DEVICE_FILE -> true;
        };
    }

    /**
     * @return how a kind of app holds a device of this type; NONE refuses the give in {@link DeviceHolder#words}. An
     *         application's releases overlap while the one before drains, so it holds only what two containers may
     *         share: a graphics card, never a device file, which may be a port one program alone may open
     */
    public @NonNull Holding holding(@NonNull DeviceHolder holder) {
        return switch (this) {
            case DISK, NIC -> holder == DeviceHolder.VIRTUAL_MACHINE || holder == DeviceHolder.SYSTEM_CONTAINER
                ? Holding.WHOLE : Holding.NONE;
            case CDROM, CARD, DRIVE -> holder == DeviceHolder.VIRTUAL_MACHINE ? Holding.WHOLE : Holding.NONE;
            case GPU -> holder == DeviceHolder.VIRTUAL_MACHINE ? Holding.WHOLE : Holding.SHARED;
            case USB -> holder == DeviceHolder.VIRTUAL_MACHINE || holder == DeviceHolder.SYSTEM_CONTAINER
                ? Holding.WHOLE : Holding.NONE;
            case DEVICE_FILE -> holder == DeviceHolder.SYSTEM_CONTAINER || holder == DeviceHolder.PROGRAM_CONTAINER
                ? Holding.SHARED : Holding.NONE;
        };
    }

    /**
     * @return when a device of this type given to a kind of app reaches it: a container made by Docker at its next
     *         restart, an Incus container at once, a virtual machine at once except a card, which Incus adds to a
     *         machine only before it starts (no hotplug of a graphics card for a virtual machine)
     */
    public @NonNull Arrival arrives(@NonNull DeviceHolder holder) {
        return switch (holder) {
            case PROGRAM_CONTAINER -> Arrival.NEXT_RESTART;
            case RELEASES -> Arrival.NEXT_DEPLOY;
            case SYSTEM_CONTAINER -> Arrival.AT_ONCE;
            case VIRTUAL_MACHINE -> switch (this) {
                case GPU, CARD -> Arrival.NEXT_START;
                case DISK, NIC, CDROM, USB, DRIVE, DEVICE_FILE -> Arrival.AT_ONCE;
            };
        };
    }

    /**
     * @return whether an app whose device of this type is gone from its server still starts: a USB device is
     *         optional (Incus {@code required=false}), any other gone device refuses the start, naming it
     */
    public boolean optional() {
        return switch (this) {
            case USB -> true;
            case DISK, NIC, CDROM, GPU, CARD, DRIVE, DEVICE_FILE -> false;
        };
    }

    /**
     * @return whether a copy, or a restore as a new app, keeps a row of this type: a device of the server has one
     *         holder, so the copy starts without it
     */
    public boolean keptByCopy() {
        return !this.fromServer();
    }

    /** @return the Incus device type a row of this type is written as */
    public @NonNull String incusType() {
        return switch (this) {
            case DISK, CDROM, DRIVE -> "disk";
            case NIC -> "nic";
            case GPU -> "gpu";
            case CARD -> "pci";
            case USB -> "usb";
            case DEVICE_FILE -> "unix-char";
        };
    }

    /** @return the member stored as {@code token}, or null when it is no member */
    public static @Nullable DeviceType parse(@Nullable Object token) {
        if (token == null) {
            return null;
        }
        String text = token.toString();
        for (DeviceType type : values()) {
            if (type.token.equals(text)) {
                return type;
            }
        }
        return null;
    }

    /**
     * @return the member stored as {@code token}
     * @throws Violations {@code device_type_unknown} when it is no member
     */
    public static @NonNull DeviceType require(@Nullable Object token) {
        DeviceType type = parse(token);
        if (type == null) {
            throw Violations.ofField("type", token == null ? null : token.toString(),
                HohenheimMicrocopy.VIOLATIONS.of("device_type_unknown")
                    .withArg("type", String.valueOf(token)));
        }
        return type;
    }
}
