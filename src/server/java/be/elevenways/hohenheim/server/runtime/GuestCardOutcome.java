package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What setting a workload's cards up inside it did that its operator is told: a file of the guest's own it changed,
 * and the cards that come up only at its next start.
 *
 * @param guestFileChanged the guest's own file given a line so it reads the cards' settings, null for none
 * @param upAtNextStart    the cards' names inside the guest that were not there to bring up yet
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GuestCardOutcome(@Nullable String guestFileChanged, @NonNull List<String> upAtNextStart) {

    /** A change that did nothing inside the guest worth saying. */
    public static final GuestCardOutcome NONE = new GuestCardOutcome(null, List.of());

    public GuestCardOutcome {
        upAtNextStart = List.copyOf(upAtNextStart);
    }
}
