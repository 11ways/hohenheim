package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * What a look at what was started after an SSH sign-in came to, the mildest first: of several looks the gravest stands.
 *
 * AIDEV-NOTE: {@link #UNKNOWN} is graver than {@link #FINE}: a sign-in of which one part could not be judged is never
 * said to be fine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum SshFound {

    /** Found fine before, by the same key on the same server: not asked again. */
    USUAL("usual"),
    FINE("fine"),
    /** No model said anything that can be used. */
    UNKNOWN("unknown"),
    /** Unsure, or something a person should see whatever a model thinks of it. */
    LOOK("look"),
    ALARM("alarm");

    private final String token;

    SshFound(@NonNull String token) {
        this.token = token;
    }

    public @NonNull String token() {
        return this.token;
    }

    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.SSH_SIGN_IN.of("found_" + this.token);
    }

    public boolean good() {
        return this == USUAL || this == FINE;
    }

    /** @return the graver of the two */
    public @NonNull SshFound or(@Nullable SshFound other) {
        return other == null || other.compareTo(this) < 0 ? this : other;
    }

    /** @return null for no look yet, and for a word this version does not know */
    public static @Nullable SshFound of(@Nullable Object token) {
        return BlastCollection.first(values(), found -> found.token.equals(token));
    }
}
