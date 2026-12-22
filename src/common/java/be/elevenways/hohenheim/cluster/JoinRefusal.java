package be.elevenways.hohenheim.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Why a server refused to join: the tokens the join call answers with, worded by the server that asked.
 *
 * AIDEV-NOTE: a wire vocabulary; a token the asking build does not declare reads as {@link #UNREADABLE}, so an older
 * or newer peer's refusal is still a refusal in words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum JoinRefusal {

    /** No waiting join code has these letters: a typo, or a code already used or replaced. */
    NO_SUCH_CODE("no_such_code"),

    /** The code waited past its life. */
    EXPIRED("expired"),

    /** Too many wrong codes came from this address; the code was not looked at. */
    TOO_MANY_TRIES("too_many_tries"),

    /** That server already has a master. */
    HAS_MASTER("has_master"),

    /** That server manages other servers itself, so it cannot get a master. */
    MANAGES_OTHERS("manages_others"),

    /**
     * Another server is being linked there, or the switch of where its code numbers come from held its lease past the
     * wait; asking again shortly may succeed.
     */
    BUSY("busy"),

    /** The request or its answer could not be read. */
    UNREADABLE("unreadable"),

    /** The server could not take its code numbers from the master, so it did not join and nothing changed. */
    CODES("codes"),

    /**
     * The server took its code numbers but giving its things their new codes took longer than the master waits, so it
     * did not join and nothing changed; asking again may succeed.
     */
    SLOW("slow"),

    /** The master speaks an older link protocol than that server (LinkProtocol): the master must be updated first. */
    MASTER_OLDER("master_older"),

    /** The master speaks a newer link protocol than that server (LinkProtocol): that server must be updated first. */
    MASTER_NEWER("master_newer");

    private final String token;

    JoinRefusal(@NonNull String token) {
        this.token = token;
    }

    /** @return the token on the wire */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the status accompanying this refusal on the join wire */
    public int status() {
        return switch (this) {
            case TOO_MANY_TRIES -> 429;
            case HAS_MASTER, MANAGES_OTHERS, BUSY, MASTER_OLDER, MASTER_NEWER -> 409;
            case NO_SUCH_CODE, EXPIRED, UNREADABLE -> 422;
            case CODES -> 502;
            case SLOW -> 503;
        };
    }

    /** @return the refusal in the words the server that asked shows */
    public @NonNull Microcopy message() {
        return HohenheimMicrocopy.VIOLATIONS.of("linked_server_join_" + this.token);
    }

    /** @return the member a token names, {@link #UNREADABLE} for one this build does not declare */
    public static @NonNull JoinRefusal byToken(@NonNull String token) {
        JoinRefusal known = BlastCollection.first(values(), refusal -> refusal.token.equals(token));
        return known != null ? known : UNREADABLE;
    }

    /**
     * @param theirs         how the other server's link protocol stands to this build's, as LinkProtocol compares it
     * @param theyAreTheMaster whether the other server is the master asking to join (this side answers the join)
     * @return the refusal of a join between the two, worded for the master; null when they speak the same one
     */
    public static @Nullable JoinRefusal ofProtocol(@Nullable LinkFailure theirs, boolean theyAreTheMaster) {
        if (theirs == null) {
            return null;
        }
        return switch (theirs) {
            case OLDER_PROTOCOL -> theyAreTheMaster ? MASTER_OLDER : MASTER_NEWER;
            case NEWER_PROTOCOL -> theyAreTheMaster ? MASTER_NEWER : MASTER_OLDER;
            case UNREACHABLE, SILENT, REFUSED, BAD_ANSWER, OTHER_SERVER -> UNREADABLE;
        };
    }
}
