package be.elevenways.hohenheim.server.runtime;

import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * How often a command lane tries to end a command's processes, and the wait between tries: one rule for the Docker
 * sandbox's kill and the Incus guest's group release.
 *
 * AIDEV-NOTE: a fork bomb at its process limit makes the daemon refuse the exec that would end it, but its processes
 * come and go as their forks fail, so a slot frees within moments (measured on darkshire: ten fork bombs at 64 pids,
 * the kill started at the latest on its third try).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KillTries {

    /** The tries, the first one included. */
    public static final int TRIES = 3;

    /** The wait between two tries. */
    public static final Duration WAIT = Duration.ofMillis(250);

    private KillTries() {
    }

    /** @return the retry loop of a kill, asking {@code judge} whether a failure is worth another try */
    public static @NonNull Retry retry(Retry.@NonNull Judge judge) {
        return Retry.of(Backoff.fixed(WAIT), TRIES).judgedBy(judge);
    }
}
