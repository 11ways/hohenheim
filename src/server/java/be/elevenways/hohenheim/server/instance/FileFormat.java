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

    /** A document the format cannot tell its owned part in, by line and column (both from 1). */
    final class Unreadable extends IllegalArgumentException {

        private final int line;
        private final int column;

        public Unreadable(@NonNull String message, int line, int column, @NonNull Throwable cause) {
            super(message, cause);
            this.line = line;
            this.column = column;
        }

        public int line() {
            return this.line;
        }

        public int column() {
            return this.column;
        }
    }

    /** @return the id a declaration names it by */
    @NonNull Identifier id();

    /**
     * @param owned the owned keys in the format's own spelling (a TOML table's name, a YAML key path)
     * @return {@code into} with the owned keys as {@code from} holds them, every other byte kept
     * @throws Unreadable when either document cannot be read without guessing which lines a key owns
     */
    @NonNull String carry(@NonNull String from, @NonNull String into, @NonNull List<String> owned);
}
