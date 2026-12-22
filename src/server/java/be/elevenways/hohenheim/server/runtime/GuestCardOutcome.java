package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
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
 * @param leftAsFound      the names inside the guest of cards nothing was written for: their operator set them up
 *                         before Hohenheim did (a virtual machine that joined before W2), or the change asked writes
 *                         nothing in this workload ({@link #untouched})
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GuestCardOutcome(@Nullable String guestFileChanged, @NonNull List<String> upAtNextStart,
                               boolean byHand, @NonNull List<String> leftAsFound) {

    /** A change that did nothing inside the guest worth saying. */
    public static final GuestCardOutcome NONE = new GuestCardOutcome(null, List.of());

    /** A card given to a guest Hohenheim cannot set it up in. */
    public static final GuestCardOutcome BY_HAND = new GuestCardOutcome(null, List.of(), true, List.of());

    public GuestCardOutcome {
        upAtNextStart = List.copyOf(upAtNextStart);
        leftAsFound = List.copyOf(leftAsFound);
    }

    /** A card set up inside its guest. */
    public GuestCardOutcome(@Nullable String guestFileChanged, @NonNull List<String> upAtNextStart) {
        this(guestFileChanged, upAtNextStart, false, List.of());
    }

    /** @return an outcome that wrote nothing for any of {@code cards}: what their rows say they hold stays as it is */
    public static @NonNull GuestCardOutcome untouched(@NonNull Collection<NetworkCard> cards) {
        return NONE.leaving(cards.stream().map(NetworkCard::guestName).toList());
    }

    /** @return this outcome, naming the cards nothing was written for */
    public @NonNull GuestCardOutcome leaving(@NonNull List<String> asFound) {
        return new GuestCardOutcome(this.guestFileChanged, this.upAtNextStart, this.byHand, asFound);
    }
}
