package be.elevenways.hohenheim.server.speed;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.protoblast.common.i18n.Microcopy;

import java.time.Instant;
import java.util.Objects;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What this server knows of a machine's speed: THE one vocabulary the side-by-side row, the Speed tab and the
 * assistant's read word it from ({@link Knowledge#words}), so they never disagree.
 *
 * AIDEV-NOTE: a managed server's state is judged by its link's state ({@link #ofLink}, an exhaustive switch over
 * LinkState): only a reachable link shows what it told as it is; every other state shows what it LAST told, dated by
 * when this server took it (core keeps a told entry's last change, PeerRecords.KeptRecord.lastChanged: a later sync
 * that found it unchanged is not recorded), with the link's state in its own words; another server at its address
 * shows nothing told as this server's. The Speed tab reads a reachable server live (SpeedHeld) and may find it older
 * ({@link #NOT_KNOWN_ON_BUILD}), silent ({@link #DID_NOT_ANSWER}) or unreadable ({@link #UNREADABLE}). Localized
 * content: the server's name is content; every sentence is SPEED copy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SpeedKnown {

    /** This server's own machine, or a computer added here: its runs as they are. */
    OWN,

    /** A managed server whose link is reachable: what it told, as last synced, or what it answers now. */
    LIVE,

    /** A managed server in any other link state: what it last told, dated, with that state in its words. */
    LAST_TOLD,

    /** Another database answers at that server's address: nothing told is shown as this server's. */
    NOT_THE_SERVER,

    /** The managed server answered that it does not know the question: its build is older. */
    NOT_KNOWN_ON_BUILD,

    /** The managed server did not answer. */
    DID_NOT_ANSWER,

    /** The managed server is reachable and knows speed, and has told nothing of it yet. */
    NEVER_TOLD,

    /** The managed server answered something this build cannot read, or broke a bound of the read. */
    UNREADABLE;

    /** @return whether numbers of it are shown: its own, or what its server last told */
    public boolean showsNumbers() {
        return switch (this) {
            case OWN, LIVE, LAST_TOLD, DID_NOT_ANSWER, UNREADABLE -> true;
            case NOT_THE_SERVER, NOT_KNOWN_ON_BUILD, NEVER_TOLD -> false;
        };
    }

    /** @return whether it is measured from here now: its own, or a managed server answering live */
    public boolean measurable() {
        return switch (this) {
            case OWN, LIVE -> true;
            case LAST_TOLD, NOT_THE_SERVER, NOT_KNOWN_ON_BUILD, DID_NOT_ANSWER, NEVER_TOLD, UNREADABLE -> false;
        };
    }

    /**
     * @param state         the managed server's link state
     * @param told          whether it told anything of its speed
     * @param notKnownThere whether its last sync found that it tells no speed: a build before it
     * @return what its told state is worth
     */
    public static @NonNull SpeedKnown ofLink(@NonNull LinkState state, boolean told, boolean notKnownThere) {
        return switch (state) {
            case OTHER_SERVER -> NOT_THE_SERVER;
            case REACHABLE -> notKnownThere ? NOT_KNOWN_ON_BUILD : told ? LIVE : NEVER_TOLD;
            case NOT_ANSWERING -> notKnownThere ? NOT_KNOWN_ON_BUILD : told ? LAST_TOLD : DID_NOT_ANSWER;
            case JOINING, NOT_CHECKED, REFUSING, OLDER_PROTOCOL, NEWER_PROTOCOL, RESTORED ->
                notKnownThere ? NOT_KNOWN_ON_BUILD : LAST_TOLD;
        };
    }

    /**
     * What this server knows of one machine.
     *
     * @param known  what it is worth
     * @param server the managed server it is told by, null for this server's own and an added computer
     * @param link   that server's link state, null for this server's own and an added computer
     * @param since  since when that state holds, as its words say it (LinkState.silentSince), or null
     * @param toldAt when this server took what that server last told of it, null when it told nothing
     */
    public record Knowledge(@NonNull SpeedKnown known, @Nullable String server, @Nullable LinkState link,
                            @Nullable Instant since, @Nullable Instant toldAt) {

        /** What this server knows of its own machines and the computers added here. */
        public static final Knowledge OWN_RUNS = new Knowledge(OWN, null, null, null, null);

        /**
         * @return what is known in words ("Does not answer since 14:02; shown as it last told it at ..."), null for
         *         numbers shown as they are
         */
        public @Nullable Microcopy words() {
            String name = Objects.requireNonNullElse(this.server, "");
            Microcopy state = this.link == null ? null : this.link.label(this.since);
            Microcopy said = switch (this.known) {
                case OWN, LIVE -> null;
                case LAST_TOLD -> state;
                case NOT_THE_SERVER -> HohenheimMicrocopy.SPEED.of("speed_known_not_the_server")
                    .withArg("state", Objects.requireNonNull(state, "a link state")).withArg("server", name);
                case NOT_KNOWN_ON_BUILD -> HohenheimMicrocopy.SPEED.of("speed_known_older").withArg("server", name);
                case DID_NOT_ANSWER -> HohenheimMicrocopy.SPEED.of("speed_known_silent").withArg("server", name);
                case NEVER_TOLD -> HohenheimMicrocopy.SPEED.of("speed_known_never_told").withArg("server", name);
                case UNREADABLE -> HohenheimMicrocopy.SPEED.of("speed_known_unreadable").withArg("server", name);
            };
            if (said == null || !this.known.showsNumbers()) {
                return said;
            }
            return this.toldAt == null ? HohenheimMicrocopy.SPEED.of("speed_known_told_none").withArg("said", said)
                : HohenheimMicrocopy.SPEED.of("speed_known_told_at").withArg("said", said).withArg("at", this.toldAt);
        }

        /** @return what an operator can do about it, in words; null when nothing is in the way */
        public @Nullable Microcopy remedy() {
            String name = Objects.requireNonNullElse(this.server, "");
            return switch (this.known) {
                case OWN, LIVE, NEVER_TOLD -> null;
                case NOT_KNOWN_ON_BUILD -> HohenheimMicrocopy.SPEED.of("speed_known_older_remedy")
                    .withArg("server", name);
                case NOT_THE_SERVER -> HohenheimMicrocopy.SPEED.of("speed_known_not_the_server_remedy")
                    .withArg("server", name);
                case LAST_TOLD, DID_NOT_ANSWER, UNREADABLE -> HohenheimMicrocopy.SPEED.of("speed_known_waits")
                    .withArg("server", name);
            };
        }
    }
}
