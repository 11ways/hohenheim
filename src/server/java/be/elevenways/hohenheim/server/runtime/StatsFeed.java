package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * A live feed of one workload's {@link StatsReading}s, followed until the consumer closes it or the workload stops.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface StatsFeed extends AutoCloseable {

    /**
     * Blocks until the next reading.
     *
     * @return the reading, or null once the feed is over (closed, the workload stopped, the transport ended)
     * @throws MissedReading when this one read failed and the feed goes on at its pace
     */
    @Nullable StatsReading next() throws MissedReading;

    /** Ends the feed; a blocked {@link #next} returns null. Closing twice is a no-op. */
    @Override void close();

    /** A read the feed could not take this time; the next one is tried at the feed's own pace. */
    final class MissedReading extends IOException {

        public MissedReading(@NonNull String message) {
            super(message);
        }
    }
}
