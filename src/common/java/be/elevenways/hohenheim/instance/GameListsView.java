package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * What an app's Players tab draws under a card's title, as {@code hohenheim:cms/hh-game-lists} draws it: in the main
 * card how many are online, or quietly why nobody can be listed (stopped, not answering), and in each card its lists'
 * switches ("only players on this list may join") and own fields ("add to whitelist"). Showing it holds the Players
 * tab's figure link, so the hub asks the lists' facts while the tab is open and not otherwise.
 *
 * @param instanceId   the app whose figure the tab follows
 * @param seed         the newest figure the hub held, in its wire shape, or null when nobody was watching
 * @param state        whether it says how many are online, or why nobody can be listed (the main card's)
 * @param count        the package's headline count fact, null for none
 * @param switches     the card's lists' switches, in the package's order
 * @param adds         the card's lists' own fields, in the package's order; empty where the viewer may send none
 * @param more         per list of the card its server answered past the bound, how many more names it had than the
 *                     card lists, in the words a read of it ends with; empty when no list was cut
 * @param target       the placed game action's invoke a field posts to
 * @param confirmParam the confirmation proof's field name
 * @param confirmProof the proof a field posts, its action asking no confirmation
 * @param returnParam  the return target's field name
 * @param returnUrl    the page a field lands back on
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GameListsView(
    int instanceId,
    @Nullable Map<String, Object> seed,
    boolean state,
    @Nullable String count,
    @NonNull List<Toggle> switches,
    @NonNull List<Add> adds,
    @NonNull List<String> more,
    @NonNull RouteTarget target,
    @NonNull String confirmParam,
    @NonNull String confirmProof,
    @NonNull String returnParam,
    @NonNull String returnUrl
) {

    /**
     * One list's own field: a typed name sent with its action.
     *
     * @param list    the list's name in the package
     * @param label   the list's words
     * @param action  the action's name, posted as the operation's action
     * @param button  the action's words
     * @param confirm whether the action destroys something, so it is confirmed first
     */
    @HawkeyeClass
    public record Add(@NonNull String list, @NonNull String label, @NonNull String action, @NonNull String button,
                      boolean confirm) {
    }

    /**
     * One list's switch, standing as its switch fact reads live and drawn only while the figure holds that fact: a
     * press posts the action turning it the other way.
     *
     * @param list    the list's name in the package
     * @param fact    the switch fact its state is read from
     * @param label   the fact's words, said beside the switch
     * @param on      the action turning it on
     * @param off     the action turning it off
     * @param offered whether the viewer may send them; otherwise the switch only says the state
     * @param formId  the id of the form a press submits, unique on the page
     */
    @HawkeyeClass
    public record Toggle(@NonNull String list, @NonNull String fact, @NonNull String label,
                         GameCardView.@NonNull Action on, GameCardView.@NonNull Action off, boolean offered,
                         @NonNull String formId) {
    }
}
