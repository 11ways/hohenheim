package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.instance.InstanceOperations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.regex.Pattern;

/**
 * The kinds of input a game package's action may ask, each one field of the game action operation's form
 * ({@link InstanceOperations#GAME_ACTION}) and one hole of the action's line, named by its token.
 *
 * AIDEV-NOTE: a closed set on purpose, the operation's own form: a new kind is a new form field there, its rule here,
 * and nothing else reads the set. A value never carries a line break or a control character, so an action sends ONE
 * line; a player is one word, so it cannot carry a second argument either.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum GameInputKind {

    /** A player's name, one word. */
    PLAYER("player", Pattern.compile("[\\p{L}\\p{N}_.\\-]{1,64}")),

    /** A free text on one line. */
    TEXT("text", Pattern.compile("[^\\p{Cntrl}]{1,256}"));

    private final @NonNull String token;
    private final @NonNull Pattern rule;

    GameInputKind(@NonNull String token, @NonNull Pattern rule) {
        this.token = token;
        this.rule = rule;
    }

    /** @return the hole it fills and the operation form field it is posted under */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the value may be sent in a line */
    public boolean admits(@NonNull String value) {
        return this.rule.matcher(value).matches();
    }

    /** @return the kind of this token, null for none */
    public static @Nullable GameInputKind forToken(@Nullable String token) {
        for (GameInputKind input : values()) {
            if (input.token.equals(token)) {
                return input;
            }
        }
        return null;
    }
}
