package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.common.routing.RouteTarget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The quick commands a game package offers on Play, drawn by the console: each a button posting the placed game
 * action, with the one input its line asks beside it.
 *
 * @param commands     the commands, in the package's order
 * @param target       the placed game action's invoke each command posts to
 * @param confirmParam the confirmation proof's field name
 * @param confirmProof the proof a command asking no confirmation posts
 * @param returnParam  the return target's field name
 * @param returnUrl    the page a command lands back on
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record GameCommandsView(
    @NonNull List<Command> commands,
    @NonNull RouteTarget target,
    @NonNull String confirmParam,
    @NonNull String confirmProof,
    @NonNull String returnParam,
    @NonNull String returnUrl
) {

    /**
     * One command.
     *
     * @param name       its action's name in the package, posted as the operation's action
     * @param label      the package author's words for it
     * @param confirm    whether it destroys something, so it is confirmed first
     * @param input      the form field its one input is posted under, null for a command asking none
     * @param inputLabel the author's words for that input, null with it
     * @param optional   whether the command may be sent without its input
     */
    @HawkeyeClass
    public record Command(@NonNull String name, @NonNull String label, boolean confirm, @Nullable String input,
                          @Nullable String inputLabel, boolean optional) {
    }
}
