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
 * What one app may hold in task sandboxes: the lower of what its declaration asks and what an operator allowed, and
 * the images of the installation's list its declaration leaves it.
 *
 * AIDEV-NOTE: everything here fails closed. A missing or zero number on either side is no sandbox; an app of a kind
 * that declares none of these fields has none; an image line without a digest is never run, so the list an operator
 * writes is exactly what can run, never what a registry's tag says today.
 *
 * @param count    the most sandboxes at once
 * @param memoryMb the most memory all of them together, each charged its memory plus its working folder, as its server
 *                 gives it and its server's ledger charges it (SandboxCapacity)
 * @param images   the digest-pinned references it may run
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SandboxBudget(int count, int memoryMb, @NonNull List<String> images) {

    /** @return whether the app may hold any sandbox at all */
    public boolean any() {
        return this.count > 0 && this.memoryMb > 0 && !this.images.isEmpty();
    }

    /** @return the app's budget as its row stands; none for a trashed app */
    public static @NonNull SandboxBudget of(@NonNull Row app) {
        if (app.get(InstanceModel.DELETED_AT) != null) {
            return new SandboxBudget(0, 0, List.of());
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
        return new SandboxBudget(count, memory, List.copyOf(images));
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
            if (at > 0 && line.length() == at + "@sha256:".length() + 64 && !line.contains(" ")) {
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
        List<String> lines = new ArrayList<>();
        if (raw == null) {
            return lines;
        }
        for (String part : String.valueOf(raw).split("[\\r\\n,]+")) {
            if (!part.isBlank()) {
                lines.add(part.trim());
            }
        }
        return lines;
    }
}
