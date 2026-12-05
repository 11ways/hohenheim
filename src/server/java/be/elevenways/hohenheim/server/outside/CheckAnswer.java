package be.elevenways.hohenheim.server.outside;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;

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
     * @param status          the web status answered, {@link CheckFailure#ANSWERED} for a kind without one
     * @param micros          how long the answer took
     * @param certificateEnds when the certificate a web address served ends, null for no certificate or kind
     */
    record Answered(int status, long micros, @Nullable Instant certificateEnds) implements CheckAnswer {

        /** An answer that served no certificate. */
        public Answered(int status, long micros) {
            this(status, micros, null);
        }
    }

    /**
     * It did not answer as asked.
     *
     * @param detail the addresses a name pointed to or the status answered; never a secret or a path
     */
    record Failed(@NonNull CheckFailure reason, @Nullable String detail) implements CheckAnswer {
    }

    /**
     * This server could not ask it: it has no address of the family, or its own guard refuses the target.
     *
     * @param why what a person must change for it to be asked; null where nothing is wrong (no address of a family)
     */
    record NotAsked(@Nullable CheckUnasked why) implements CheckAnswer {
    }

    /** The one answer of a server that could not ask, nothing being wrong. */
    CheckAnswer NOT_ASKED = new NotAsked(null);

    /** The answer of a server whose outbound guard refuses the target: no public address. */
    CheckAnswer REFUSED = new NotAsked(CheckUnasked.NOT_PUBLIC);
}
