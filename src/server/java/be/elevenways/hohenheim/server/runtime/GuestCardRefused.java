package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * A card on a network of one's own that Hohenheim did not set up inside a guest, said in the reader's words: the
 * guest's network setup is one it cannot tell, a file of its own is not in a shape it changes, or the card did not
 * come up.
 *
 * AIDEV-NOTE: the message stays technical English for the log; {@link #words} is what an operator and an assistant
 * read (the reason of {@code network_member_attach_failed} and its siblings), as {@link GuestUnreachable} does.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestCardRefused extends IOException {

    private final @NonNull Microcopy words;

    GuestCardRefused(@NonNull Microcopy words, @NonNull String message, @Nullable Throwable cause) {
        super(message, cause);
        this.words = words;
    }

    /** @return a refusal said in {@code words}, its log line {@code message} */
    static @NonNull GuestCardRefused of(@NonNull Microcopy words, @NonNull String message) {
        return new GuestCardRefused(words, message, null);
    }

    /** @return the words of a violations key */
    static @NonNull Microcopy key(@NonNull String key) {
        return HohenheimMicrocopy.VIOLATIONS.of(key);
    }

    /** @return why the card was not set up, in the reader's words */
    public @NonNull Microcopy words() {
        return this.words;
    }

    /**
     * THE reading of a card change's failure for a person: this refusal's words, a guest out of reach in its own,
     * anything else as the failure said it.
     */
    public static @NonNull Microcopy reasonOf(@NonNull Throwable failure) {
        GuestCardRefused refused = AsyncFailures.first(failure, GuestCardRefused.class);
        if (refused != null) {
            return refused.words();
        }
        GuestUnreachable unreachable = AsyncFailures.first(failure, GuestUnreachable.class);
        if (unreachable != null) {
            return unreachable.words();
        }
        return Microcopy.literal(String.valueOf(failure.getMessage()));
    }
}
