package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * A guest cannot hold a command's limits (its process cap and the kill of everything it starts), or cannot run it as
 * its user with that user's groups, so the command was not run at all.
 *
 * AIDEV-NOTE: the message stays the technical English the log and the tests key on; {@link #words} is what a reader
 * gets, as for {@link GuestUnreachable}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestCannotHold extends IOException {

    private final @NonNull String wordsKey;

    public GuestCannotHold(@NonNull String message) {
        this(message, "guest_command_cannot_hold");
    }

    private GuestCannotHold(@NonNull String message, @NonNull String wordsKey) {
        super(message);
        this.wordsKey = wordsKey;
    }

    /** @return a guest without the tools that run a command as its user with that user's groups (setpriv, getent) */
    static @NonNull GuestCannotHold cannotSwitchUser(@NonNull String message) {
        return new GuestCannotHold(message, "guest_command_cannot_switch_user");
    }

    /** @return a guest that cannot keep a followed command's record ({@link IncusFollowedCommands}) */
    static @NonNull GuestCannotHold cannotFollow(@NonNull String message) {
        return new GuestCannotHold(message, "guest_command_cannot_follow");
    }

    /** @return the refusal in the reader's words */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.VIOLATIONS.of(this.wordsKey);
    }

    /** @return the refusal in its own words when the failure is or was caused by one, null for any other failure */
    public static @Nullable Violations refusalOf(@Nullable Throwable failure) {
        GuestCannotHold refusal = failure == null ? null : AsyncFailures.first(failure, GuestCannotHold.class);
        return refusal == null ? null : Violations.ofForm(refusal.words());
    }
}
