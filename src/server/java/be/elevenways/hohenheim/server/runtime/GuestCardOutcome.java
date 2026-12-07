package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What setting a workload's cards up inside it did that its operator is told: a file of the guest's own it changed,
 * the cards that come up only at its next start, and whether the card is the operator's to set up inside it.
 *
 * @param guestFileChanged the guest's own file given a line so it reads the cards' settings, null for none
 * @param upAtNextStart    the cards' names inside the guest that were not there to bring up yet
 * @param byHand           whether nothing was set up inside the guest, which Hohenheim cannot reach there (a virtual
 *                         machine whose agent does not answer, or a system other than Linux): its operator sets the
 *                         card up by hand
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GuestCardOutcome(@Nullable String guestFileChanged, @NonNull List<String> upAtNextStart,
                               boolean byHand) {

    /** A change that did nothing inside the guest worth saying. */
    public static final GuestCardOutcome NONE = new GuestCardOutcome(null, List.of());

    /** A card given to a guest Hohenheim cannot set it up in. */
    public static final GuestCardOutcome BY_HAND = new GuestCardOutcome(null, List.of(), true);

    public GuestCardOutcome {
        upAtNextStart = List.copyOf(upAtNextStart);
    }

    /** A card set up inside its guest. */
    public GuestCardOutcome(@Nullable String guestFileChanged, @NonNull List<String> upAtNextStart) {
        this(guestFileChanged, upAtNextStart, false);
    }
}
