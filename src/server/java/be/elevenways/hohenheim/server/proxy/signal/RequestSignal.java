package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.protoblast.common.annotation.BlastDiscoverable;
import be.elevenways.protoblast.common.registry.Identifier;
import io.undertow.util.HeaderMap;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * One thing a request to a served site can say about who sent it, read from the request beside the answer it got.
 * Implementations register themselves; judging one more kind of site ships one class.
 *
 * AIDEV-NOTE: every path a member names was replayed over a week of two servers' real traffic without blocking one
 * search engine or person. A path nobody replayed is not added. What the later members name was replayed over fourteen
 * days of six servers (2026-12-30).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastDiscoverable(registrar = "be.elevenways.hohenheim.server.proxy.signal.RequestSignals#register")
public interface RequestSignal {

    /** What this signal is registered under. */
    @NonNull Identifier id();

    /**
     * Whether a request is one this signal could say something about.
     */
    boolean watches(@NonNull Asked asked);

    /**
     * What the answer to a request this signal watches says.
     *
     * @return null when that answer makes the request none of this signal's business, so it counts as unwatched
     */
    @Nullable Outcome judge(@NonNull Asked asked, @NonNull Answer answer);

    /**
     * @return what of the question counts once a day however often it is asked, null where each time counts
     */
    default @Nullable String countedOnce(@NonNull Asked asked) {
        return null;
    }

    /**
     * What a request was answered.
     *
     * @param refusedHere whether the address's own access rules refused it, so the site never saw it
     */
    record Answer(int status, @NonNull HeaderMap headers, boolean refusedHere) {

        /** @return whether the answer says there is nothing at the path */
        public boolean missing() {
            return this.status == 404 || this.status == 410;
        }

        /** @return whether what was asked was given */
        public boolean given() {
            return this.status >= 200 && this.status < 300 || this.status == 304;
        }

        /** @return whether the visitor was sent elsewhere for it */
        public boolean elsewhere() {
            return this.status >= 300 && this.status < 400 && this.status != 304;
        }
    }

    /**
     * What an answer established.
     *
     * @param eventType the security event it is, null when the answer does not tell what happened
     */
    record Outcome(@Nullable String eventType) {

        /** The request is watched and its answer does not say how it ended: neither held against nor in favour. */
        public static final Outcome UNKNOWN = new Outcome(null);
    }
}
