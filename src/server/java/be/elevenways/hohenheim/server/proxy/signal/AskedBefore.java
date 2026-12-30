package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Which questions were counted already, so one question never counts twice: a browser and a scanner alike ask again where
 * a redirect sends them, and some signals count the same thing once a day ({@link RequestSignal#countedOnce}).
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class AskedBefore {

    public static final AskedBefore INSTANCE = new AskedBefore(Now::millis);

    private static final int MOST = 20_000;
    private static final long REDIRECT_MS = Duration.ofMinutes(1).toMillis();
    private static final long ONCE_MS = Duration.ofDays(1).toMillis();

    private final LongSupplier clock;

    /** Until when a question counts for nothing, the one noted longest ago first; guarded by this object's monitor. */
    private final Map<String, Long> until = new LinkedHashMap<>();

    AskedBefore(@NonNull LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Notes a question a signal found something in.
     *
     * @param elsewhere whether its answer sent the visitor elsewhere, so the same question may follow
     * @return whether it was counted before
     */
    public synchronized boolean isRepeat(@NonNull Asked asked, boolean elsewhere, @NonNull RequestSignal signal) {
        long now = this.clock.getAsLong();
        String once = signal.countedOnce(asked);
        String key = asked.ip() + " " + signal.id() + " " + (once == null ? asked.path() : once);
        Long before = this.until.get(key);
        if (before != null && now < before) {
            return true;
        }
        if (once != null || elsewhere) {
            this.until.remove(key);
            this.until.put(key, now + (once != null ? ONCE_MS : REDIRECT_MS));
            if (this.until.size() > MOST) {
                this.until.remove(this.until.keySet().iterator().next());
            }
        }
        return false;
    }
}
