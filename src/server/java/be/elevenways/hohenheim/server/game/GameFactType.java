package be.elevenways.hohenheim.server.game;

import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How a fact's answer reads as a value, registered in {@link GameFactTypes}: the value a card, a list cell and the
 * overview are handed, in its wire shape (a count as {@code {count, maximum}}, a text as a string, players as a list
 * of names).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GameFactType {

    /** @return the id a package names it by */
    @NonNull Identifier id();

    /** @return whether it is a count, the only type a package's headline and a {@code maximum} may name */
    boolean counts();

    /** @return whether its value names the players online, the list a card draws each player's menu beside */
    boolean listsPlayers();

    /**
     * @param raw     what the answer holds for the fact: a structured value or the text a pattern found
     * @param maximum what it holds for the fact's maximum, null for none
     * @return the value in its wire shape, null when the answer holds none this type reads
     */
    @Nullable Object value(@Nullable Object raw, @Nullable Object maximum);

    /**
     * @param value a value this type read, in its wire shape
     * @return the value as one line of plain text, the way a tool's read says it (a count as {@code 3/20})
     */
    @NonNull String said(@NonNull Object value);
}
