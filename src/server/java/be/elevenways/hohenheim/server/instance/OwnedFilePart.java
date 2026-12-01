package be.elevenways.hohenheim.server.instance;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The part of an app's config file Hohenheim owns, as the app's package declares it: the file, in one of the app's
 * volumes, its format, the keys of it that are Hohenheim's and when the app has the file at all. Every other byte of
 * the file is its owner's.
 *
 * @param volume the name of the app volume the file is in
 * @param file   the file's path inside that volume, relative and never leaving it
 * @param format how the file reads
 * @param owns   the keys Hohenheim writes, in the format's own spelling, never empty
 * @param when   what the app's environment holds for its server to read the file; while it does not, the app's
 *               config file at that path is not staged
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record OwnedFilePart(@NonNull String volume, @NonNull String file, @NonNull FileFormat format,
                            @NonNull List<String> owns, @NonNull EnvironmentWhen when) {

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

    /** @return this part as one app's file carries it ({@link FileFormat#forApp}) */
    public @NonNull OwnedFilePart forApp(int appId) {
        FileFormat bound = this.format.forApp(appId);
        return bound == this.format ? this : new OwnedFilePart(this.volume, this.file, bound, this.owns, this.when);
    }
}
