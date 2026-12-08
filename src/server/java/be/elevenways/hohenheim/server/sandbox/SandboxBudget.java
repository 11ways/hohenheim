package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one app may hold in sandboxes of every tier: for tasks the lower of what its declaration asks and what an
 * operator allowed, and the images of the installation's list its declaration leaves it; for computers what an
 * operator allowed alone.
 *
 * AIDEV-NOTE: everything here fails closed. A missing or zero number on either side is no sandbox; an app of a kind
 * that declares none of these fields has none; an image line without a digest is never run, so the list an operator
 * writes is exactly what can run, never what a registry's tag says today. Which tiers an app may hold is read from
 * these allowances (SandboxTier.allowedBy), never stored beside them.
 *
 * @param count           the most task sandboxes at once
 * @param memoryMb        the most memory all of them together, each charged its memory plus its working folder, as
 *                        its server gives it and its server's ledger charges it (SandboxCapacity)
 * @param images          the digest-pinned references its tasks may run
 * @param computers       the most computers it may hold, running or stopped
 * @param runningMemoryMb the most memory its running computers may hold together
 * @param diskGb          the most root disk all its computers together may have
 * @param largestDiskGb   the largest root disk one computer may have; 0 leaves {@link #diskGb} the only bound
 * @param computerImages  the Incus images its computers may run
 * @param networks        the tokens of the networks it may put a sandbox on beyond a task's none
 * @param folderMb        the most all its folders together may hold, each counted at its size limit, in MB
 * @param largestFolderMb the largest size limit one folder may have; 0 leaves {@link #folderMb} the only bound
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SandboxBudget(int count, int memoryMb, @NonNull List<String> images, int computers, int runningMemoryMb,
                            int diskGb, int largestDiskGb, @NonNull List<String> computerImages,
                            @NonNull List<String> networks, int folderMb, int largestFolderMb) {

    private static final SandboxBudget NONE = new SandboxBudget(0, 0, List.of(), 0, 0, 0, 0, List.of(), List.of(), 0,
        0);

    /** @return whether the app may hold any sandbox at all, of any tier */
    public boolean any() {
        return !SandboxTiers.allowedBy(this).isEmpty();
    }

    /** @return the app's budget as its row stands; none for a trashed app */
    public static @NonNull SandboxBudget of(@NonNull Row app) {
        if (app.get(InstanceModel.DELETED_AT) != null) {
            return NONE;
        }
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        int count = Math.min(number(settings, ApplicationKind.SANDBOXES.getName()),
            number(settings, ApplicationKind.SANDBOXES_ALLOWED.getName()));
        int memory = Math.min(number(settings, ApplicationKind.SANDBOX_MEMORY_MB.getName()),
            number(settings, ApplicationKind.SANDBOX_MEMORY_ALLOWED_MB.getName()));
        Set<String> narrowed = new LinkedHashSet<>(lines(settings.get(ApplicationKind.SANDBOX_IMAGES.getName())));
        List<String> images = new ArrayList<>();
        for (String pinned : installationImages()) {
            if (narrowed.isEmpty() || narrowed.contains(pinned) || narrowed.contains(nameOf(pinned))) {
                images.add(pinned);
            }
        }
        Set<String> computerNarrowed = new LinkedHashSet<>(
            lines(settings.get(ApplicationKind.COMPUTER_IMAGES_ALLOWED.getName())));
        List<String> computerImages = new ArrayList<>();
        for (String image : installationComputerImages()) {
            if (computerNarrowed.isEmpty() || computerNarrowed.contains(image)
                    || computerNarrowed.contains(remoteless(image))) {
                computerImages.add(image);
            }
        }
        return new SandboxBudget(count, memory, List.copyOf(images),
            number(settings, ApplicationKind.COMPUTERS_ALLOWED.getName()),
            number(settings, ApplicationKind.COMPUTER_MEMORY_ALLOWED_MB.getName()),
            number(settings, ApplicationKind.COMPUTER_DISK_ALLOWED_GB.getName()),
            number(settings, ApplicationKind.COMPUTER_DISK_LARGEST_GB.getName()),
            List.copyOf(computerImages),
            List.copyOf(lines(settings.get(ApplicationKind.SANDBOX_NETWORKS_ALLOWED.getName()))),
            number(settings, ApplicationKind.FOLDER_ALLOWED_MB.getName()),
            number(settings, ApplicationKind.FOLDER_LARGEST_MB.getName()));
    }

    /**
     * @param asked an Incus image as the app names it: the whole line of the list, or the line without its remote
     * @return the line it names among this budget's computer images, null when it names none
     */
    public @Nullable String resolveComputerImage(@Nullable String asked) {
        String wanted = asked == null ? "" : asked.trim();
        if (wanted.isEmpty()) {
            return null;
        }
        for (String image : this.computerImages) {
            if (image.equals(wanted) || remoteless(image).equals(wanted)) {
                return image;
            }
        }
        return null;
    }

    /** @return the installation's computer images, in the order the setting lists them */
    public static @NonNull List<String> installationComputerImages() {
        List<String> images = new ArrayList<>();
        for (String line : lines(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.COMPUTER_IMAGES))) {
            if (HohenheimSettings.Sandboxes.imageLineValid(line)) {
                images.add(line);
            }
        }
        return images;
    }

    /** @return whether the installation lists an image of any tier, without which no app is granted anything */
    public static boolean anyTierListed() {
        return !installationImages().isEmpty() || !installationComputerImages().isEmpty();
    }

    /**
     * @return an Incus image without its remote ({@code images:debian/13} is {@code debian/13}): the alias a system
     *         container resolves on the images server, the only remote its kind reads
     */
    public static @NonNull String remoteless(@NonNull String image) {
        int colon = image.indexOf(':');
        return colon < 0 ? image : image.substring(colon + 1);
    }

    /**
     * @param asked an image as the app names it: its name and tag as the list writes them, or the whole pinned line
     * @return the pinned reference it names among this budget's images, null when it names none
     */
    public @Nullable String resolve(@Nullable String asked) {
        String wanted = asked == null ? "" : asked.trim();
        if (wanted.isEmpty()) {
            return null;
        }
        for (String pinned : this.images) {
            if (pinned.equals(wanted) || nameOf(pinned).equals(wanted)) {
                return pinned;
            }
        }
        return null;
    }

    /** @return the installation's sandbox images that carry a digest, in the order the setting lists them */
    public static @NonNull List<String> installationImages() {
        List<String> pinned = new ArrayList<>();
        for (String line : lines(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.ALLOWED_IMAGES))) {
            int at = line.indexOf("@sha256:");
            if (at > 0 && line.length() == at + "@sha256:".length() + 64
                    && HohenheimSettings.Sandboxes.imageLineValid(line)) {
                pinned.add(line);
            }
        }
        return pinned;
    }

    /** @return a pinned reference without its digest: the name and tag an app asks it by */
    private static @NonNull String nameOf(@NonNull String pinned) {
        int at = pinned.indexOf('@');
        return at < 0 ? pinned : pinned.substring(0, at);
    }

    private static int number(@NonNull Map<String, Object> settings, @NonNull String name) {
        Integer value = RawValues.parsedInt(settings.get(name));
        return value == null ? 0 : Math.max(0, value);
    }

    /** @return the non-blank lines (or comma-separated parts) of a stored text, trimmed */
    private static @NonNull List<String> lines(@Nullable Object raw) {
        return HohenheimSettings.Sandboxes.imageLines(raw);
    }
}
