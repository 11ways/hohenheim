package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Registry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The package managers whose words this Hohenheim reads.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PackageManagers {

    public static final Registry<PackageManager> REGISTRY =
        Registry.autoLoaded(HohenheimIds.id("package_manager"));

    /** Debian's own, and that of what is made from it. */
    public static final PackageManager APT = register(new AptPackages());

    private PackageManagers() {
    }

    private static @NonNull PackageManager register(@NonNull PackageManager manager) {
        REGISTRY.add(manager.id(), PackageManagers.class, manager);
        return manager;
    }

    /** @return the package manager that speaks for the machine that printed this, null when none here does */
    public static @Nullable PackageManager of(@NonNull String said) {
        return speaking(sections(said));
    }

    /**
     * @param said what updates-read printed, whole
     * @return the machine's state; one no package manager here speaks for has its system and kernel alone
     */
    public static @NonNull SystemState read(@NonNull String said) {
        Map<String, List<String>> sections = sections(said);
        PackageManager manager = speaking(sections);
        return manager == null ? SystemState.of(sections, null) : manager.read(sections);
    }

    private static @Nullable PackageManager speaking(@NonNull Map<String, List<String>> sections) {
        for (PackageManager manager : REGISTRY) {
            if (manager.speaksFor(sections)) {
                return manager;
            }
        }
        return null;
    }

    private static @NonNull Map<String, List<String>> sections(@NonNull String said) {
        Map<String, List<String>> sections = new LinkedHashMap<>();
        List<String> section = null;
        for (String line : said.split("\n")) {
            if (line.startsWith("@@ ")) {
                section = new ArrayList<>();
                sections.put(line.substring(3).strip(), section);
            } else if (section != null) {
                section.add(line);
            }
        }
        return sections;
    }
}
