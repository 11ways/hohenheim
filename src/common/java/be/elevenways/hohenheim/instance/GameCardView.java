package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One card of a game package on its app's Play tab, as {@code hohenheim:cms/hh-game-card} draws it: the facts it
 * shows, followed live over the app's ONE figure link, and the menu each player carries.
 *
 * @param instanceId the app whose figure the card follows
 * @param seed       the newest figure the hub held, in its wire shape, or null when nobody was watching
 * @param title      the package author's words over the card
 * @param count      the count fact said beside the title as how many are online, null for none
 * @param players    the players fact listed with each player's menu, null for none
 * @param facts      the other facts, each a line of label and value
 * @param menu       what each player's menu offers, null where the viewer may send none
 * @param allPlayers the app's Players tab, linked from a players card; null where the package declares no lists
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GameCardView(
    int instanceId,
    @Nullable Map<String, Object> seed,
    @NonNull String title,
    @Nullable String count,
    @Nullable String players,
    @NonNull List<Fact> facts,
    @Nullable GamePlayerMenu menu,
    @Nullable String allPlayers
) {

    /**
     * A fact line of a card.
     *
     * @param name  its name in the package, the key of its value in a figure
     * @param label the package author's words for it
     */
    @HawkeyeClass
    public record Fact(@NonNull String name, @NonNull String label) {
    }

    /**
     * An action of a player's menu.
     *
     * @param name    its name in the package, posted as the operation's action
     * @param label   the package author's words for it
     * @param confirm whether it destroys something, so it is confirmed first
     */
    @HawkeyeClass
    public record Action(@NonNull String name, @NonNull String label, boolean confirm) {
    }
}
