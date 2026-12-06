package be.elevenways.hohenheim.shared;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A shared folder's one page (board FO153 screen 3): where it lives, what it holds and the room left, the apps using
 * it with where it is inside each and whether each may write, and the group its writers share.
 *
 * @param livesOn  the storage area it lives on, in words
 * @param holds    what it holds as last measured, "Not measured" where its area cannot say
 * @param roomLeft the room left under its size limit, or of its area for one without a limit
 * @param group    the line naming the group its writers share
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SharedFolderPageView(@NonNull Microcopy livesOn, @NonNull Microcopy holds, @NonNull Microcopy roomLeft,
                                   @NonNull List<Use> uses, @NonNull Microcopy group) {

    /**
     * One app using it.
     *
     * @param href     the app's page, empty for a reader who does not open it
     * @param inside   where the folder is inside the app
     * @param access   "May read" or "Read and write"
     * @param waits    what the running app gets at its next restart (the folder, or losing it), null for nothing
     * @param takeAway its Take away, null for a reader offered none or a folder already taken away
     * @param restart  the app's own Restart while a change waits for it, null otherwise
     */
    @HawkeyeClass
    public record Use(@NonNull String key, @NonNull String app, @NonNull String href, @NonNull String inside,
                      @NonNull Microcopy access, @Nullable Microcopy waits, @Nullable InvokeActionState takeAway,
                      @Nullable InvokeActionState restart) {
    }
}
