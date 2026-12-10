package be.elevenways.hohenheim.cluster;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a link call answered 401 or 404 is about, as the {@link #KEY} of its body says it: the one vocabulary that
 * tells a call the other side does not know from a thing of a known call that is gone.
 *
 * AIDEV-NOTE: a wire vocabulary; the builds before it sent these same words. A token this build does not declare reads
 * as none ({@link #byToken}): the caller then says the other side did not answer, never "update it".
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum LinkCallError {

    /** The key names no linked server (401). */
    UNKNOWN_KEY("unknown key"),

    /** The path, surface or op is one this build does not serve: the call itself is not known (404). */
    UNKNOWN_CALL("unknown call"),

    /** The call is known, but the order it names was not given, expired, or was forgotten in a restart (404). */
    NO_SUCH_ORDER("no such order"),

    /** The call is known, but the run it names was never carried to the server telling it (404). */
    NO_SUCH_RUN("no such run");

    /** The body key the token is answered under. */
    public static final String KEY = "error";

    private final String token;

    LinkCallError(@NonNull String token) {
        this.token = token;
    }

    /** @return the token on the wire */
    public @NonNull String token() {
        return this.token;
    }

    /** @return the member an answer's token names, null for none or one this build does not declare */
    public static @Nullable LinkCallError byToken(@Nullable Object token) {
        for (LinkCallError error : values()) {
            if (error.token.equals(token)) {
                return error;
            }
        }
        return null;
    }
}
