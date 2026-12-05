package be.elevenways.hohenheim.server.instance;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;

/**
 * The prompt an install disc's boot loader stands on before it boots, as its machine's console prints it, and the key
 * that answers it: what lets a machine that starts with install media in a drive boot its installer by itself.
 *
 * AIDEV-NOTE: measured on daystrom 2026-12-05 (Incus 7.3, OVMF, the El Torito EFI image of Microsoft's Windows Server
 * 2025 evaluation ISO on a USB optical drive, an empty NVMe root disk): the firmware tries the root disk, then the disc,
 * whose cdboot.efi prints the prompt on the serial console too, followed by one dot each half second, and gives up
 * about 3 s later ("Time out", then PXE). A space written to the serial console while the dots run is taken: the boot
 * loader goes on loading from the disc. The prompt is only ever reached when the firmware found nothing to boot on the
 * disks before the disc (the root disk holds the higher boot priority, IncusDeviceLane), so a machine running its own
 * system never meets it; and a prompt is answered only while it stands, never after anything else was printed.
 *
 * @param text   what the boot loader prints, without its countdown dots
 * @param answer the key written to the console to accept it
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public record BootPrompt(@NonNull String text, @NonNull String answer) {

    /** Windows install media booted in UEFI mode (cdboot.efi); the no-prompt image exists only on a rebuilt ISO. */
    public static final BootPrompt WINDOWS_DISC = new BootPrompt("Press any key to boot from CD or DVD", " ");

    /**
     * How long after a start the console is watched for the prompt: the firmware reached it 3 s after start on
     * daystrom, and a bigger machine's firmware takes longer to get past its disks. Past it the console is let go.
     */
    public static final Duration WINDOW = Duration.ofSeconds(60);

    /**
     * @return whether the prompt stands at the end of the console text: printed, and followed by nothing but its own
     *         countdown dots
     */
    public boolean standsAtEndOf(@NonNull CharSequence console) {
        int at = console.toString().lastIndexOf(this.text);
        if (at < 0) {
            return false;
        }
        for (int index = at + this.text.length(); index < console.length(); index++) {
            if (console.charAt(index) != '.') {
                return false;
            }
        }
        return true;
    }

    /**
     * @return the prompt a start of this instance answers: the disc's, while install media sits in one of its drives;
     *         null for every other start
     */
    static @Nullable BootPrompt awaitedBy(int instanceId) {
        return InstanceDevices.hasInstallMedia(instanceId) ? WINDOWS_DISC : null;
    }
}
