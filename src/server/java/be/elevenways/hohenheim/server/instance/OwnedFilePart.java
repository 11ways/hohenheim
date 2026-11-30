package be.elevenways.hohenheim.server.instance;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The part of an app's config file Hohenheim owns, as the app's package declares it: the file, in one of the app's
 * volumes, its format and the keys of it that are Hohenheim's. Every other byte of the file is its owner's.
 *
 * @param volume the name of the app volume the file is in
 * @param file   the file's path inside that volume, relative and never leaving it
 * @param format how the file reads
 * @param owns   the keys Hohenheim writes, in the format's own spelling, never empty
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record OwnedFilePart(@NonNull String volume, @NonNull String file, @NonNull FileFormat format,
                            @NonNull List<String> owns) {

    public OwnedFilePart {
        owns = List.copyOf(owns);
        if (owns.isEmpty()) {
            throw new IllegalArgumentException("An owned part of " + file + " owns no key");
        }
    }

    /** @return the file's container path when its volume is mounted at {@code volumeRoot} */
    public @NonNull String pathUnder(@NonNull String volumeRoot) {
        return (volumeRoot.endsWith("/") ? volumeRoot : volumeRoot + "/") + this.file;
    }
}
