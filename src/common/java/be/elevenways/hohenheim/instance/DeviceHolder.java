package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The kinds of app a device of the server can be given to, each declared by its kind
 * ({@code InstanceKindHandler.deviceHolder}); what each holds of each device is the fact {@link DeviceType#holding}.
 *
 * AIDEV-NOTE: a third axis beside {@link WorkloadIsolation}: a system container and a single program in a container
 * share the server's kernel alike, yet Incus gives a container a USB device and Docker does not.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum DeviceHolder {

    /** A virtual machine: its own drivers, so it takes a device whole. */
    VIRTUAL_MACHINE,

    /** A whole Linux system in a container (Incus): the server's drivers, so it shares or takes what they serve. */
    SYSTEM_CONTAINER,

    /** A single program in a container (Docker): the server's drivers, given device files at its create. */
    PROGRAM_CONTAINER;

    /** @return the stored token, as a read names it */
    public @NonNull String token() {
        return switch (this) {
            case VIRTUAL_MACHINE -> "virtual_machine";
            case SYSTEM_CONTAINER -> "system_container";
            case PROGRAM_CONTAINER -> "program_container";
        };
    }

    /** @return the one quiet sentence saying what this kind of app takes of the server's devices, and why */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.INSTANCE_DEVICE.of("holder_" + this.token());
    }
}
