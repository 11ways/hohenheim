package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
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
     * @return the format as it carries the file of one app; the same format for one whose owned keys hold alike for
     *         every app (a proxy's file is bound to its proxy, whose game addresses say which forced hosts are
     *         Hohenheim's)
     */
    default @NonNull FileFormat forApp(int appId) {
        return this;
    }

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

    /**
     * The owned keys an owner's own document holds with another value than Hohenheim's: what a write of that document
     * into the app's file would change of Hohenheim's part. A key the document lacks is no change: the carry writes it.
     *
     * AIDEV-NOTE: each key is carried back from the owner's document into the carried one; a key whose node comes
     * back other than Hohenheim's, in the format's {@link #spelling}, is the owner's change. The proxy's file overrides
     * it: its owned part is entries of two tables, named one by one.
     *
     * @param from    Hohenheim's own document, rendered
     * @param written the owner's document
     * @return those keys, in {@code owned}'s order
     * @throws Unreadable when either document cannot be read without guessing
     * @throws Taken      when a key Hohenheim writes is the owner's entry in {@code written}
     */
    default @NonNull List<String> overridden(@NonNull String from, @NonNull String written,
                                             @NonNull List<String> owned) {
        String carried = this.carry(from, written, owned, false);
        List<String> changed = new ArrayList<>();
        for (String key : owned) {
            if (!this.spelling(this.carry(written, carried, List.of(key), false)).equals(this.spelling(carried))) {
                changed.add(key);
            }
        }
        return changed;
    }

    /**
     * @return the document as the format reads it, a spelling that means nothing in it evened out (YAML's quotes
     *         around a plain scalar), so a program that rewrites its own file is no owner changing a key
     */
    default @NonNull String spelling(@NonNull String document) {
        return document;
    }

    /**
     * @return the refusal of an owner's write that changes one of Hohenheim's keys, before its {@code name},
     *         {@code path} and {@code key}: it names what changes that key instead
     */
    default @NonNull Microcopy ownedKeyRefusal() {
        return HohenheimMicrocopy.VIOLATIONS.of("config_file_part_owned");
    }

    /**
     * @param appId the app whose file holds the owner's entry
     * @param key   the key the owner's entry holds that Hohenheim writes too
     * @return the refusal of a write meeting the owner's entry under a key Hohenheim writes, before its {@code name}
     *         and {@code path}: it names who else holds that key where the format knows it
     */
    default @NonNull Microcopy takenRefusal(int appId, @NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of("config_file_part_key_taken").withArg("key", key);
    }
}
