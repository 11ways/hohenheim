package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * A config file's format as an owned part of it is carried, registered in {@link FileFormats}: what "a key Hohenheim
 * owns" is in it and how that key's text goes from Hohenheim's document into the one the app holds.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface FileFormat {

    /**
     * A document the format cannot tell its owned part in, by line and column (both from 1), and whose document it
     * is: Hohenheim's own (the rendered config-file row) or the one the workload holds.
     */
    final class Unreadable extends IllegalArgumentException {

        private final int line;
        private final int column;
        private final boolean own;

        public Unreadable(@NonNull String message, int line, int column, boolean own, @NonNull Throwable cause) {
            super(message, cause);
            this.line = line;
            this.column = column;
            this.own = own;
        }

        public int line() {
            return this.line;
        }

        public int column() {
            return this.column;
        }

        /** @return whether the unreadable document is Hohenheim's own, not the workload's */
        public boolean own() {
            return this.own;
        }
    }

    /** A key Hohenheim would write that the workload's file already holds as its owner's own entry. */
    final class Taken extends IllegalArgumentException {

        private final String key;

        public Taken(@NonNull String key) {
            super("The owner's file already holds " + key);
            this.key = key;
        }

        public @NonNull String key() {
            return this.key;
        }
    }

    /** @return the id a declaration names it by */
    @NonNull Identifier id();

    /** @return whether a declaration may name {@code key} as an owned key of a file in this format */
    boolean names(@NonNull String key);

    /**
     * @param owned       the owned keys in the format's own spelling (a TOML table's name, a YAML key path)
     * @param withdrawing whether the staging carries a write that made {@code from} from {@code into} as the workload
     *                    held it, so an entry of an owned table {@code from} lacks was withdrawn by that write; false
     *                    (a deploy's staging) keeps such an entry as the owner's. A format whose owned keys are
     *                    Hohenheim's whole (TOML tables, YAML key paths) carries them alike either way
     * @return {@code into} with the owned keys as {@code from} holds them, every other byte kept
     * @throws Unreadable when either document cannot be read without guessing which lines a key owns
     * @throws Taken      when a key Hohenheim writes is the owner's in {@code into}
     */
    @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned,
                          boolean withdrawing);

    /**
     * @param owned the owned keys in the format's own spelling
     * @return the owned keys {@code document}, the owner's own copy, gives no place to, which a carry would skip
     *         without a word; empty for a format that writes such a key itself
     * @throws Unreadable when the document cannot be read
     */
    @NonNull List<String> placeless(@NonNull String document, @NonNull List<String> owned);
}
