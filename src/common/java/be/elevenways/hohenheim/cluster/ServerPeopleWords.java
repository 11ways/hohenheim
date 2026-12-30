package be.elevenways.hohenheim.cluster;

import be.elevenways.hawkeye.common.copy.CopySet;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Arrays;
import java.util.Collection;

/**
 * The words of the questions {@link ServerPeopleCard#question} asks in the browser, sent with the page that may ask them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerPeopleWords implements CopySet {

    /** Each word by what it says; a question draws no other. */
    enum Word {
        KEEP("linked_server_keep_ask"),
        STAYING("linked_server_keep_stay"),
        LOSING("linked_server_keep_lose"),
        KEEP_THESE("linked_server_keep_these"),
        OPEN("linked_server_open_ask"),
        OPENED("linked_server_open_body"),
        SEEING("linked_server_open_others"),
        OPEN_NOW("linked_server_open"),
        CANCEL("linked_server_cancel");

        private final @NonNull String key;

        Word(@NonNull String key) {
            this.key = key;
        }

        @NonNull Microcopy copy() {
            return HohenheimMicrocopy.LINKED_SERVER.of(this.key);
        }
    }

    @Override
    public @NonNull Collection<Microcopy> words() {
        return Arrays.stream(Word.values()).map(Word::copy).toList();
    }
}
