package be.elevenways.hohenheim.shared;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * A server's shared folders on its own page (board FO153 screen 1): each with where it lives and how many apps use it,
 * and the Make a shared folder link.
 *
 * @param make the make form under this server, empty for a reader offered none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerSharedFoldersView(@NonNull List<Folder> folders, @NonNull String make) {

    /**
     * One shared folder.
     *
     * @param href   its own page
     * @param livesOn the storage area it lives on, in words
     */
    @HawkeyeClass
    public record Folder(@NonNull String key, @NonNull String name, @NonNull String href, @NonNull Microcopy livesOn,
                         long apps) {
    }
}
