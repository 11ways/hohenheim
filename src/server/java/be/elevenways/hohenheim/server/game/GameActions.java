package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * A game action's line: the action its app's package declares, its holes filled from the asked values, each value
 * judged by its input kind before it is placed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GameActions {

    private GameActions() {
    }

    /**
     * @return the line to send
     * @throws Violations {@code game_action_unknown} naming the actions the app's package declares for one it does not
     *                    declare, {@code game_action_none} for an app whose package declares none (or that has none),
     *                    {@code game_action_input} for a value its kind refuses or a required one missing
     */
    public static @NonNull String line(@NonNull Row instance, InstanceOperations.@NonNull GameActionInput input) {
        GamePackage declared = GamePackages.of(instance);
        String name = input.action() == null ? "" : input.action().strip();
        GamePackage.Action action = declared == null ? null : declared.actions().get(name);
        if (action == null) {
            // R6: "has no action list. Pick one of the actions it lists" read as a package listing none.
            Microcopy why = declared == null || declared.actions().isEmpty()
                ? HohenheimMicrocopy.VIOLATIONS.of("game_action_none").withArg("action", name)
                : HohenheimMicrocopy.VIOLATIONS.of("game_action_unknown").withArg("action", name)
                    .withArg("actions", declared.actions().keySet().stream().map(Microcopy::literal).toList());
            throw Violations.ofField(InstanceOperations.GAME_ACTION_NAME.getName(), name, why);
        }
        String line = action.send();
        for (Map.Entry<GameInputKind, GamePackage.Input> asked : action.inputs().entrySet()) {
            GameInputKind kind = asked.getKey();
            String hole = "{" + kind.token() + "}";
            String value = valueOf(kind, input);
            if (value.isEmpty() && asked.getValue().optional()) {
                // An optional input left out takes the space before its hole with it.
                line = line.replace(" " + hole, "").replace(hole, "");
                continue;
            }
            if (!kind.admits(value)) {
                throw Violations.ofField(kind.token(), value, HohenheimMicrocopy.VIOLATIONS.of("game_action_input")
                    .withArg("input", asked.getValue().label()));
            }
            line = line.replace(hole, value);
        }
        return line.strip();
    }

    private static @NonNull String valueOf(@NonNull GameInputKind kind,
                                           InstanceOperations.@NonNull GameActionInput input) {
        @Nullable String value = switch (kind) {
            case PLAYER -> input.player();
            case TEXT -> input.text();
        };
        return value == null ? "" : value.strip();
    }
}
