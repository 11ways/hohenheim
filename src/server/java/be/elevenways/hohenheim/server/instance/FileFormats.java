package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.text.TomlTables;
import be.elevenways.protoblast.common.text.YamlKeys;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The registry of the config file formats an owned part may be declared in ({@link FileFormat}), and Hohenheim's
 * own: TOML, whose owned keys are top-level tables (protoblast's {@link TomlTables}), and block-style YAML, whose
 * owned keys are dotted key paths (protoblast's {@link YamlKeys}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class FileFormats {

    public static final Registry<FileFormat> REGISTRY = Registry.autoLoaded(HohenheimIds.id("file_format"));

    /** TOML: an owned key is a top-level table, its body carried whole. */
    public static final FileFormat TOML = register(new FileFormat() {
        @Override
        public @NonNull Identifier id() {
            return HohenheimIds.id("toml");
        }

        @Override
        public @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned) {
            try {
                return TomlTables.carry(from, into, owned);
            } catch (TomlTables.FormatException unreadable) {
                throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                    unreadable);
            }
        }
    });

    /** Block-style YAML: an owned key is a dotted key path, its node carried whole. */
    public static final FileFormat YAML = register(new FileFormat() {
        @Override
        public @NonNull Identifier id() {
            return HohenheimIds.id("yaml");
        }

        @Override
        public @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned) {
            try {
                return YamlKeys.carry(from, into, owned);
            } catch (YamlKeys.FormatException unreadable) {
                throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                    unreadable);
            }
        }
    });

    private FileFormats() {
    }

    private static @NonNull FileFormat register(@NonNull FileFormat format) {
        REGISTRY.add(format.id(), FileFormats.class, format);
        return format;
    }
}
