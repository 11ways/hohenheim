package be.elevenways.hohenheim.server.outside;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What one ask of one target over one family came back with.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface CheckAnswer permits CheckAnswer.Answered, CheckAnswer.Failed, CheckAnswer.NotAsked {

    /**
     * It answered as asked.
     *
     * @param status the web status answered, {@link CheckFailure#ANSWERED} for a kind without one
     * @param micros how long the answer took
     */
    record Answered(int status, long micros) implements CheckAnswer {
    }

    /**
     * It did not answer as asked.
     *
     * @param detail the addresses a name pointed to or the status answered; never a secret or a path
     */
    record Failed(@NonNull CheckFailure reason, @Nullable String detail) implements CheckAnswer {
    }

    /** This server could not ask it: it has no address of the family, or its own guard refuses the target. */
    record NotAsked() implements CheckAnswer {
    }

    /** The one answer of a server that could not ask. */
    CheckAnswer NOT_ASKED = new NotAsked();
}
