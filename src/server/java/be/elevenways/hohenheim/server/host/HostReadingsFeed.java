package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.runtime.StatsFeed;
import be.elevenways.hohenheim.server.runtime.StatsReading;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;

/**
 * A server's own kernel as a live feed while its page is open: what the minute sweep's reading (HostReadings) says of
 * its processor, memory and network, taken every {@link #INTERVAL}, as the stats hub takes an app's.
 *
 * AIDEV-NOTE: a reading's processor is the whole machine's ticks (busy against every tick of every core), its memory in
 * use is what the sweep keeps as used (the ZFS cache counted as cache) of all of it, and its bytes are the real cards'
 * alone, so the live figure and the kept minute say the same thing. A server that does not answer one read is a missed
 * reading (the hub tells its viewers the figures stopped) and is read again at the feed's pace; only a close ends it.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HostReadingsFeed implements StatsFeed {

    /** How often the kernel is read while somebody watches. */
    public static final Duration INTERVAL = Duration.ofSeconds(2);

    private final @NonNull Row server;
    private final @NonNull HostShell shell;
    private final Object lock = new Object();
    private boolean closed;
    private long nextAt;

    /** A feed of the server's kernel over its own shell. */
    public HostReadingsFeed(@NonNull Row server) {
        this(server, HostShell.forHost(server));
    }

    HostReadingsFeed(@NonNull Row server, @NonNull HostShell shell) {
        this.server = server;
        this.shell = shell;
    }

    @Override
    public @Nullable StatsReading next() throws MissedReading {
        synchronized (this.lock) {
            long wait;
            while (!this.closed && (wait = this.nextAt - Now.millis()) > 0) {
                try {
                    this.lock.wait(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            if (this.closed) {
                return null;
            }
            this.nextAt = Now.millis() + INTERVAL.toMillis();
        }
        HostReadings.Reading reading = HostReadings.readLive(this.server, this.shell);
        if (reading == null) {
            throw new MissedReading("Server " + this.server.get(HostModel.ID) + " did not answer its reading");
        }
        return readingOf(reading, Now.millis());
    }

    @Override
    public void close() {
        synchronized (this.lock) {
            this.closed = true;
            this.lock.notifyAll();
        }
    }

    /** @return the kernel's reading as the hub decodes every feed's */
    static @NonNull StatsReading readingOf(HostReadings.@NonNull Reading reading, long at) {
        HostReadings.Counters counters = reading.processor();
        long received = 0;
        long sent = 0;
        for (HostReadings.Card card : reading.cards()) {
            received += card.receivedBytes();
            sent += card.sentBytes();
        }
        return new StatsReading(at, counters == null ? null
                : new StatsReading.CpuCounters(counters.busy(), counters.total()), Math.max(1, reading.cores()),
            reading.usedBytes(), reading.memory().totalBytes(), received, sent);
    }
}
