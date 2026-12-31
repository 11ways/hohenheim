package be.elevenways.hohenheim.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Why a tool call a master carried to a server it manages came back without that server's answer, worded by the
 * master as the tool's answer.
 *
 * AIDEV-NOTE: a wire vocabulary for {@link #answeredByTheServer} members only; a token the master's build does not
 * declare reads as {@link #REFUSED} ({@link #byToken}), so an older or newer server's refusal still says nothing was
 * changed there.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum CarriedCallRefusal {

    /** Nothing reached the server for a call that may change something: nothing was changed. */
    NOT_ANSWERING("not_answering"),

    /** A call that only reads got no answer: nothing is read from the server now, and nothing changed. */
    READ_NOT_ANSWERING("read_not_answering"),

    /** A call that may change something was sent and got no usable answer: it may or may not have been carried out. */
    MAY_HAVE_ARRIVED("may_have_arrived"),

    /** The server refuses this server's key, or another server answers at its address: nothing was sent or done. */
    REFUSED("refused"),

    /** The server speaks an older link protocol than this one: no call is carried there until it is updated. */
    OLDER_PROTOCOL("older_protocol"),

    /** The server speaks a newer link protocol than this one: no call is carried there until this one is updated. */
    NEWER_PROTOCOL("newer_protocol"),

    /**
     * The server does not know what this call asks (its path, surface, tool, operation or shape): that call alone is
     * refused, nothing was changed, and updating that server lets it take it.
     */
    NOT_KNOWN("not_known"),

    /**
     * The server holding the thing is no longer linked to this one. Whoever is not shown that server, or is given
     * nothing on it, is answered the same, so its name is not told.
     */
    GONE("gone"),

    /** The caller is no account of this server (nobody, a machine's key): no rights are kept for it. Nothing is sent. */
    NOT_ADMINISTRATOR("not_administrator"),

    /** The server lets its master only look, by its own setting: it refuses every call before reading it. */
    ONLY_LOOK("only_look");

    private final String token;

    CarriedCallRefusal(@NonNull String token) {
        this.token = token;
    }

    /** @return the token on the wire */
    public @NonNull String token() {
        return this.token;
    }

    /**
     * @return whether the managed server answers this refusal itself, as its token on the wire: only that its master
     *         may but look, since a server runs a call on its master's word and refuses nobody the master speaks for
     */
    public boolean answeredByTheServer() {
        return switch (this) {
            case NOT_ANSWERING, READ_NOT_ANSWERING, MAY_HAVE_ARRIVED, REFUSED, OLDER_PROTOCOL, NEWER_PROTOCOL,
                 NOT_KNOWN, GONE, NOT_ADMINISTRATOR -> false;
            case ONLY_LOOK -> true;
        };
    }

    /**
     * @param name the managed server's name, as this server calls it
     * @return the refusal in the words the tool answers with
     */
    public @NonNull Microcopy message(@NonNull String name) {
        return HohenheimMicrocopy.LINKED_SERVER.of("linked_server_tool_" + this.token).withArg("name", name);
    }

    /** @return the member a server's token names, {@link #REFUSED} for one this build does not let a server answer */
    public static @NonNull CarriedCallRefusal byToken(@Nullable Object token) {
        for (CarriedCallRefusal refusal : values()) {
            if (refusal.answeredByTheServer() && refusal.token.equals(token)) {
                return refusal;
            }
        }
        return REFUSED;
    }

    /**
     * @return the member whose words these are ({@link #message}), null for words of no carried call's refusal: how a
     *         carrier's refusal that reached a caller only as its words is told apart (CarriedReads keeps no token)
     */
    public static @Nullable CarriedCallRefusal ofWords(@Nullable Microcopy words) {
        if (words == null) {
            return null;
        }
        return BlastCollection.first(values(), refusal -> refusal.message("").key().equals(words.key()));
    }
}
