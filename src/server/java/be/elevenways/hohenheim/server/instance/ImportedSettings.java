package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What a new imported machine took over from its own file ({@link InstanceKindHandler#takeOverImported}).
 *
 * @param settings the settings it is created with, the file's values in those left at their defaults
 * @param config   the configuration its file carried, as the record keeps it; null for a file that carries none
 * @param lines    what was taken over and what was not, one sentence per setting, then what the create says of its
 *                 file's room
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ImportedSettings(@NonNull Map<String, Object> settings, @Nullable String config,
                               @NonNull List<Microcopy> lines) {

    /** @return the settings unchanged and nothing told, for a file that carries no configuration */
    public static @NonNull ImportedSettings none(@NonNull Map<String, Object> settings) {
        return new ImportedSettings(settings, null, List.of());
    }

    /** @return these settings with {@code line} told after their own lines, or unchanged for none */
    public @NonNull ImportedSettings telling(@Nullable Microcopy line) {
        if (line == null) {
            return this;
        }
        List<Microcopy> told = new ArrayList<>(this.lines);
        told.add(line);
        return new ImportedSettings(this.settings, this.config, List.copyOf(told));
    }
}
