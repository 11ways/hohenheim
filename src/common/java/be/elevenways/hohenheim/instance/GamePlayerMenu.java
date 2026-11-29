package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * The game package's actions one player's menu offers, as {@code hohenheim:cms/hh-game-player-menu} posts them: on a
 * Play card's player and on a Players tab row alike.
 *
 * @param actions      the actions, in the package's order
 * @param target       the placed game action's invoke each action posts to
 * @param confirmParam the confirmation proof's field name
 * @param confirmProof the proof an action that needs no confirmation posts
 * @param returnParam  the return target's field name
 * @param returnUrl    the page an action lands back on
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GamePlayerMenu(
    @NonNull List<GameCardView.Action> actions,
    @NonNull RouteTarget target,
    @NonNull String confirmParam,
    @NonNull String confirmProof,
    @NonNull String returnParam,
    @NonNull String returnUrl
) {
}
