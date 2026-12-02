package be.elevenways.hohenheim.server.game;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * How a fact's answer reads as a value, registered in {@link GameFactTypes}: the value a card, a list cell and the
 * overview are handed, in its wire shape (a count as {@code {count, maximum}}, a text as a string, players as a list
 * of names, a time per player as {@code {name: seconds}}, a switch as a boolean).
 *
 * AIDEV-NOTE: what a Players tab row and a list's switch show is a fact ON the type ({@link #playerColumn},
 * {@link #switches}), never a switch over type ids elsewhere: a new type says where it is drawn, or is drawn nowhere.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GameFactType {

    /**
     * The column of the Players tab a list naming a fact of this type in its {@code columns} draws, one per type.
     *
     * @param header the column's header, Hohenheim's words for what the type IS ("Online for")
     * @param headed whether the header is drawn; false where each cell says it itself ("Operator")
     * @param quiet  whether the cells read as a quiet mark beside the row rather than a value
     */
    record PlayerColumn(@NonNull Microcopy header, boolean headed, boolean quiet) {
    }

    /** @return the id a package names it by */
    @NonNull Identifier id();

    /** @return whether it is a count, the only type a package's headline and a {@code maximum} may name */
    boolean counts();

    /** @return whether its value names players, the list a card draws each player's menu beside and a list's rows */
    boolean listsPlayers();

    /** @return whether every find of an {@code each} pattern is one entry of its value, its groups the entry's parts */
    default boolean readsEach() {
        return this.listsPlayers();
    }

    /** @return whether its value is on or off, the state a list's switch stands in */
    default boolean switches() {
        return false;
    }

    /** @return whether a Play card draws its value as a line of words; false for one only a list draws */
    default boolean drawnOnCards() {
        return true;
    }

    /** @return the Players tab column a list naming a fact of this type draws, null for a type no row shows */
    default @Nullable PlayerColumn playerColumn() {
        return null;
    }

    /**
     * @param value  a value this type read, in its wire shape
     * @param player the player a row names
     * @return what that row's {@link #playerColumn} cell says of the player, null for nothing
     */
    default @Nullable Microcopy cellOf(@NonNull Object value, @NonNull String player) {
        return null;
    }

    /**
     * @param raw     what the answer holds for the fact: a structured value, the text a pattern found, or for an
     *                {@code each} fact every find's groups, in order
     * @param maximum what it holds for the fact's maximum, null for none
     * @return the value in its wire shape, null when the answer holds none this type reads
     */
    @Nullable Object value(@Nullable Object raw, @Nullable Object maximum);

    /**
     * @param value  a value this type read, in its wire shape
     * @param access the reader, whose words a length of time is said in
     * @return the value as one line of plain text, the way a tool's read says it (a count as {@code 3/20})
     */
    @NonNull String said(@NonNull Object value, @NonNull AccessContext access);
}
