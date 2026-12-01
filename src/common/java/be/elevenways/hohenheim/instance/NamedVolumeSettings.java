package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.RawValues;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@code volumes} settings key a container app or template declared its Docker named volumes in (volume name to
 * container path) before the plain container kind mounted declared host volumes, and its one reading.
 *
 * AIDEV-NOTE: FROZEN for the container kind: since 2026-12-01 a {@code hohenheim:docker_container} declares its volumes
 * as {@code instance_volumes} / {@code instance_template_volumes} rows, so this key on one of its records names named
 * volumes an older deploy made that the app's move has not carried yet (ContainerVolumeMoves), or a template M014
 * converted. A stack service still writes the same key as its own settings field (StackServiceKind.VOLUMES), which is
 * why the daemon-volume lane reads every kind through {@link #of}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NamedVolumeSettings {

    /** The settings key. */
    public static final String KEY = "volumes";

    private NamedVolumeSettings() {
    }

    /**
     * @return each declared volume's name to its container path, in declaration order; blank names and paths left out.
     *     The stored shape is a map; a list of {@code {name, value}} entries reads as the old settings form wrote it.
     */
    public static @NonNull Map<String, String> of(@Nullable Map<?, ?> settings) {
        Map<String, String> volumes = new LinkedHashMap<>();
        Object declared = settings == null ? null : settings.get(KEY);
        if (declared instanceof List<?> entries) {
            for (Object entry : entries) {
                Map<?, ?> row = RawValues.map(entry);
                put(volumes, row.get("name"), row.get("value"));
            }
            return volumes;
        }
        RawValues.map(declared).forEach((name, path) -> put(volumes, name, path));
        return volumes;
    }

    private static void put(@NonNull Map<String, String> volumes, @Nullable Object name, @Nullable Object path) {
        if (name != null && !String.valueOf(name).isBlank() && path != null && !String.valueOf(path).isBlank()) {
            volumes.put(String.valueOf(name), String.valueOf(path).strip());
        }
    }

    /** @return a copy of the settings without the key, the given map unchanged */
    public static @NonNull Map<String, Object> without(@Nullable Map<?, ?> settings) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (settings != null) {
            settings.forEach((key, value) -> copy.put(String.valueOf(key), value));
        }
        copy.remove(KEY);
        return copy;
    }
}
