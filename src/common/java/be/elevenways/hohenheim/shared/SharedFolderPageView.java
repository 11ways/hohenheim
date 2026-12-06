package be.elevenways.hohenheim.shared;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A shared folder's one page (board FO153 screens 3 and 5): where it lives, what it holds and the room left, the apps
 * using it with where it is inside each and whether each may write, and whose its files are.
 *
 * @param livesOn    the storage area it lives on, or the other machine's folder, in words
 * @param holds      what it holds as last measured, "Not measured" where its area cannot say
 * @param roomLeft   the room left under its size limit, or of its area for one without a limit
 * @param group      the line saying whose its files are: the group its writers share, or the other machine's
 * @param away       the warning that the other machine's folder is away, null while it is there or on this server
 * @param awayDetail what that means for its apps, null with no warning
 * @param computers  where a computer opens a folder on another machine, null for one on this server
 * @param seen       when Hohenheim last looked at a folder on another machine and what that look knew, null for one
 *                   on this server
 * @param refused    why the last mount or ticket of a folder on another machine was refused, null for none
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SharedFolderPageView(@NonNull Microcopy livesOn, @NonNull Microcopy holds, @NonNull Microcopy roomLeft,
                                   @NonNull List<Use> uses, @NonNull Microcopy group, @Nullable Microcopy away,
                                   @Nullable Microcopy awayDetail, @Nullable Microcopy computers,
                                   @Nullable Microcopy seen, @Nullable Microcopy refused) {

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
