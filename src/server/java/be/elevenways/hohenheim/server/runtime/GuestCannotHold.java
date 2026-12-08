package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * A guest cannot hold a command's limits (its process cap and the kill of everything it starts), so the command was
 * not run at all.
 *
 * AIDEV-NOTE: the message stays the technical English the log and the tests key on; {@link #words} is what a reader
 * gets, as for {@link GuestUnreachable}.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestCannotHold extends IOException {

    public GuestCannotHold(@NonNull String message) {
        super(message);
    }

    /** @return the refusal in the reader's words */
    public @NonNull Microcopy words() {
        return HohenheimMicrocopy.VIOLATIONS.of("guest_command_cannot_hold");
    }

    /** @return the refusal in its own words when the failure is or was caused by one, null for any other failure */
    public static @Nullable Violations refusalOf(@Nullable Throwable failure) {
        GuestCannotHold refusal = failure == null ? null : AsyncFailures.first(failure, GuestCannotHold.class);
        return refusal == null ? null : Violations.ofForm(refusal.words());
    }
}
