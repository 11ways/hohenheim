package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * THE facts of computing on a graphics card a container shares, by the card's maker: the device files beside its
 * video ones that its maker's compute programs go through, or why computing is not offered for it.
 *
 * AIDEV-NOTE: only what can be proven is offered (GP1, 2026-12-17). AMD: its compute programs (ROCm) open /dev/kfd
 * besides the render node, so that file is given, and only where the server's read lists it (the amdgpu driver makes
 * it). Intel: its compute programs (Level Zero, OpenCL) go through the render node a shared card already gives, so
 * there is nothing more to give and no choice to make. NVIDIA: its programs need NVIDIA's container runtime on the
 * server, which Hohenheim does not set up. Any other maker is not known here: refused, never guessed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CardCompute {

    /** AMD's PCI maker id. */
    public static final String AMD = "1002";

    /** Intel's PCI maker id. */
    public static final String INTEL = "8086";

    /** NVIDIA's PCI maker id. */
    public static final String NVIDIA = "10de";

    /**
     * AMD's PCI maker id of its processors and the functions they carry (Linux's PCI_VENDOR_ID_AMD); its graphics,
     * the processor's own too, carry {@link #AMD} (Linux's PCI_VENDOR_ID_ATI).
     */
    public static final String AMD_PROCESSOR = "1022";

    private CardCompute() {
    }

    /**
     * What computing on one card asks.
     *
     * @param files   the device files its holder is given beside the card's own, empty when refused
     * @param refusal why computing is not offered for it, null when it is
     */
    public record Door(@NonNull List<String> files, @Nullable Microcopy refusal) {

        public Door {
            files = List.copyOf(files);
        }
    }

    /**
     * @param card    a graphics card of the server, as its read lists it
     * @param reading that read
     * @param server  the server's name, as the words say it
     * @return the door to computing on it, or why there is none
     */
    public static @NonNull Door of(HostDevices.@NonNull Listed card, HostDevices.@NonNull Reading reading,
                                   @NonNull String server) {
        String vendor = card.vendor();
        String key;
        if (vendor == null) {
            key = "device_compute_unknown";
        } else {
            switch (vendor) {
                case AMD -> {
                    if (reading.nodes().containsKey(HostDevices.KFD)) {
                        return new Door(List.of(HostDevices.KFD), null);
                    }
                    // A read kept before nodes were read says nothing of /dev/kfd: not read, never "none".
                    key = reading.nodes().isEmpty() ? "device_compute_unread" : "device_compute_no_kfd";
                }
                case INTEL -> key = "device_compute_intel";
                case NVIDIA -> key = "device_compute_nvidia";
                default -> key = "device_compute_unknown";
            }
        }
        return new Door(List.of(), HohenheimMicrocopy.VIOLATIONS.of(key).withArg("device", card.modelWords())
            .withArg("server", server));
    }
}
