package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * What a virtual machine's own system can drive without extra drivers: the one vocabulary its {@code guest_drivers}
 * setting and its driver's disks and pointer read.
 *
 * AIDEV-NOTE: a fact of the GUEST, never a bus per device. Measured on daystrom 2026-12-05 (Incus 7.3): a disk's
 * {@code io.bus} takes nvme, virtio-blk, virtio-scsi (the default) and usb, never sata or ide; an ISO on usb is a USB
 * mass-storage optical drive (usb-bot + scsi-cd), hot-plugged into a running machine; the root disk's bus changes
 * only while the machine is stopped. Windows Setup has no inbox virtio driver, so on the default it sees neither its
 * own install media nor the disk; every Incus machine's keyboard and tablet are virtio too, which a guest without
 * the driver never turns on, so its pointer falls back to relative PS/2 moves its own acceleration bends.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GuestDrivers {

    /** Its own virtio drivers, the Linux catalog guests' and a Windows guest's once it has them: the daemon default. */
    VIRTIO("virtio"),

    /**
     * Standard hardware only, for an installer without virtio drivers such as Windows: install media in a USB
     * optical drive, its disks on NVMe and a USB tablet for the pointer.
     */
    STANDARD("standard");

    /** The settings key a machine kind declares this vocabulary under. */
    public static final String SETTING = "guest_drivers";

    private final @NonNull String token;

    GuestDrivers(@NonNull String token) {
        this.token = token;
    }

    /** @return the stored settings token */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the guest needs its devices on standard hardware rather than the daemon's virtio defaults */
    public boolean standardHardware() {
        return switch (this) {
            case VIRTIO -> false;
            case STANDARD -> true;
        };
    }

    /** @return the drivers in a few words */
    public @NonNull Microcopy label() {
        return switch (this) {
            case VIRTIO -> HohenheimMicrocopy.HOHENHEIM_FIELD.of("guest_drivers_virtio");
            case STANDARD -> HohenheimMicrocopy.HOHENHEIM_FIELD.of("guest_drivers_standard");
        };
    }

    /** @return the member stored as {@code token}; VIRTIO for a missing or unknown one, the daemon's own default */
    public static @NonNull GuestDrivers fromToken(@Nullable Object token) {
        GuestDrivers known = StoredEnum.fromStored(values(), drivers -> drivers.token, Texts.stringOrNull(token),
            "guest drivers", "a guest's settings");
        return known != null ? known : VIRTIO;
    }

    /** @return the drivers a machine's settings declare under {@link #SETTING} */
    public static @NonNull GuestDrivers of(@NonNull Map<String, ?> settings) {
        return fromToken(settings.get(SETTING));
    }

    /** @return the settings field over this vocabulary, VIRTIO by default, never cleared */
    public static @NonNull EnumField field() {
        EnumField.Builder builder = EnumField.builder(SETTING);
        for (GuestDrivers drivers : values()) {
            builder.value(drivers.token, value -> value.label(drivers.label()));
        }
        return builder.defaultValue(VIRTIO.token).keepsAValue()
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(SETTING))
            .help(HohenheimMicrocopy.HELP.of(SETTING)).build();
    }
}
