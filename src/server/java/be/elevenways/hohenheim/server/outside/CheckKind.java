package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One kind of ask (a web address, a port, a name, a ping, a report), registered in {@link CheckKinds}: a new kind is
 * one more class.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface CheckKind {

    /** @return the token a watched thing names it by */
    @NonNull String token();

    /** @return what the watch form calls it ("A web address") */
    @NonNull Microcopy label();

    /** @return whether it is asked once per IP family the target has; false asks it once over none */
    boolean perFamily();

    /** @return whether only the server that holds a thing of this kind asks it (a ping, a report) */
    boolean askedByOwnerOnly();

    /**
     * @return whether an ask of this kind goes out to the network; false for one judged from what reached this server
     *         (a report), whose answer never depends on the asker seeing out
     */
    default boolean asksOut() {
        return true;
    }

    /**
     * Asks the target once.
     *
     * @param family the family asked over, null for a kind asked over none and for a server's ask of itself
     * @return what came back; {@link CheckAnswer#NOT_ASKED} when this server cannot ask it so
     */
    @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family, @NonNull CheckAsker asker);

    /** @return the alert's subject when it stopped answering ("Jellyfin cannot be reached at films.example.be") */
    default @NonNull Microcopy down(@NonNull CheckTarget target, @Nullable CheckFamily family) {
        return family == null
            ? HohenheimMicrocopy.OUTSIDE_CHECK.of("down_subject").withArg("name", target.name())
                .withArg("address", target.shownAddress())
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("down_subject_family").withArg("name", target.name())
                .withArg("family", family.label());
    }

    /** @return the subject of its one reminder, a day into the outage */
    default @NonNull Microcopy still(@NonNull CheckTarget target) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("still_subject").withArg("name", target.name())
            .withArg("address", target.shownAddress());
    }

    /** @return the subject when it answers again */
    default @NonNull Microcopy again(@NonNull CheckTarget target) {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("again_subject").withArg("name", target.name())
            .withArg("address", target.shownAddress());
    }
}
