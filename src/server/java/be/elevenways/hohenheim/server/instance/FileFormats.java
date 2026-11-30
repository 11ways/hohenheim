package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.protoblast.common.text.TomlTables;
import be.elevenways.protoblast.common.text.YamlKeys;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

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

    /** The splice of one format, its refusal carrying its line and column. */
    @FunctionalInterface
    private interface Splice {
        @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned);
    }

    /** The owned keys of one format a document gives no place to. */
    @FunctionalInterface
    private interface Placeless {
        @NonNull List<String> in(@NonNull String document, @NonNull List<String> owned);
    }

    /** A {@code key: 'value'} or {@code key: "value"} line, its quotes the second group. */
    private static final Pattern QUOTED_SCALAR = Pattern.compile("(?m)^([ \\t]*[^#\\s][^:#]*:[ \\t]+)(['\"])(.*)\\2"
        + "([ \\t]*(#.*)?)$");

    /** TOML: an owned key is a top-level table, named bare (a dotted name would be a sub-table), its body carried. */
    public static final FileFormat TOML = register("toml", key -> !key.isBlank() && !key.contains("."),
        TomlTables::carry, (document, owned) -> {
            Set<String> tables = TomlTables.tables(document);
            return owned.stream().filter(table -> !tables.contains(table)).toList();
        }, document -> document);

    /**
     * Block-style YAML: an owned key is a dotted key path, its node carried whole. A path the owner's own file lacks is
     * not refused (the coordinator's ruling of 2026-11-30 names TOML tables); it is left as the workload has it. Quotes
     * around a one-line scalar mean nothing (Paper writes its file again without them).
     */
    public static final FileFormat YAML = register("yaml",
        key -> !key.isBlank() && !List.of(key.split("\\.", -1)).contains(""), YamlKeys::carry,
        (document, owned) -> List.of(), document -> QUOTED_SCALAR.matcher(document).replaceAll("$1$3$4"));

    private FileFormats() {
    }

    /** @param spelling the document as the format reads it ({@link FileFormat#spelling}) */
    private static @NonNull FileFormat register(@NonNull String name, @NonNull Predicate<String> names,
                                                @NonNull Splice splice, @NonNull Placeless placeless,
                                                @NonNull UnaryOperator<String> spelling) {
        FileFormat format = new FileFormat() {
            @Override
            public @NonNull Identifier id() {
                return HohenheimIds.id(name);
            }

            @Override
            public boolean names(@NonNull String key) {
                return names.test(key);
            }

            @Override
            public @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned,
                                         boolean withdrawing) {
                // Hohenheim's own document is read alone first, so a refusal says whose file cannot be read.
                carried(splice, from, from, owned, true);
                return carried(splice, from, into, owned, false);
            }

            @Override
            public @NonNull List<String> placeless(@NonNull String document, @NonNull List<String> owned) {
                try {
                    return placeless.in(document, owned);
                } catch (TomlTables.FormatException unreadable) {
                    throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(),
                        true, unreadable);
                }
            }

            @Override
            public @NonNull String spelling(@NonNull String document) {
                return spelling.apply(document);
            }
        };
        REGISTRY.add(format.id(), FileFormats.class, format);
        return format;
    }

    private static @NonNull String carried(@NonNull Splice splice, @NonNull String from, @NonNull String into,
                                           @NonNull List<String> owned, boolean own) {
        try {
            return splice.carry(from, into, owned);
        } catch (TomlTables.FormatException unreadable) {
            throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(), own,
                unreadable);
        } catch (YamlKeys.FormatException unreadable) {
            throw new FileFormat.Unreadable(unreadable.getMessage(), unreadable.line(), unreadable.column(), own,
                unreadable);
        }
    }
}
