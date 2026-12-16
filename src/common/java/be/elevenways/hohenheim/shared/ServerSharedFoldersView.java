package be.elevenways.hohenheim.shared;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's shared folders on its own page (board FO153 screen 1): each with where it lives, how many apps use it and
 * what it holds, the Make a shared folder link, whether the server serves them to computers (board FO183 screens 1
 * and 8) and, on the server Hohenheim itself runs on, whether they and apps' files are opened over SFTP.
 *
 * @param make    the make form under this server, empty for a reader offered none
 * @param serving the switch that serves them to computers, null for a reader offered none
 * @param sftp    the SFTP switch, null for a reader offered none or a server Hohenheim does not run on
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerSharedFoldersView(@NonNull List<Folder> folders, @NonNull String make, @Nullable Serving serving,
                                      @Nullable Sftp sftp) {

    /**
     * One shared folder.
     *
     * @param href    its own page
     * @param livesOn the storage area it lives on, in words
     * @param holds   what it holds as last measured, null where nothing measured says it
     */
    @HawkeyeClass
    public record Folder(@NonNull String key, @NonNull String name, @NonNull String href, @NonNull Microcopy livesOn,
                         long apps, @Nullable Microcopy holds) {
    }

    /**
     * The server's "Serve shared folders to computers": its switch, where they answer, and what is under way or wrong.
     *
     * @param on           whether the server is switched to serve them
     * @param press        where the switch posts to turn it the other way, empty while it cannot be pressed
     * @param where        where computers open them, and that the internet never does
     * @param installs     what switching it on installs, said while it is off; null while it is on
     * @param installing   that Samba is being installed now, null while it is not
     * @param refused      why it cannot be switched on, null when it can
     * @param settingsHref where the firewall rules the refusal names are switched on, empty without a refusal
     * @param notAsSet     the warning that it does not serve them as set, with since when; null while it does
     * @param notAsSetMeans what that means for its folders, null with no warning
     * @param notAsSetWhy  why, as the attention item says it; null with no warning
     */
    @HawkeyeClass
    public record Serving(boolean on, @NonNull String press, @NonNull Microcopy where,
                          @Nullable Microcopy installs, @Nullable Microcopy installing, @Nullable Microcopy refused,
                          @NonNull String settingsHref, @Nullable Microcopy notAsSet,
                          @Nullable Microcopy notAsSetMeans, @Nullable Microcopy notAsSetWhy) {
    }

    /**
     * The SFTP switch of the server Hohenheim itself runs on: shared folders and apps' files opened from anywhere.
     *
     * @param on     whether it is switched on
     * @param press  where the switch posts to turn it the other way
     * @param where  where and how they are opened, said while it is on; what switching it on does while it is off
     * @param failed why it is on but does not run, null while it runs or is off
     */
    @HawkeyeClass
    public record Sftp(boolean on, @NonNull String press, @NonNull Microcopy where, @Nullable Microcopy failed) {
    }
}
