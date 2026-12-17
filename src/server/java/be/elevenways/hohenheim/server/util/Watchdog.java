package be.elevenways.hohenheim.server.util;

import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.thread.ScheduledJob;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * THE deadline scheduler of the daemon clients: one process-global runner that fires the "close the channel /
 * destroy the process" task of a stalled exchange.
 *
 * AIDEV-NOTE: a watchdog task only CLOSES something (a socket, a subprocess), which never blocks for long, so every
 * transport shares this runner instead of each class owning a timer of its own. The runner's timer hands every due
 * task to its pool, so one slow {@code destroyForcibly} can never delay another exchange's deadline. Every task runs
 * detached (a DETACHED runner): a deadline or a sweep is this runner's own work, never the continuation of the
 * request that armed it.
 *
 * @author  Jelle De Loecker
 * @since   0.1.0
 */
public final class Watchdog {

    private static final JobRunner RUNNER = JobRunner.createProcessGlobal("hohenheim-watchdog",
        JobRunner.CallerContext.DETACHED);

    private Watchdog() {
    }

    /** One armed deadline. */
    public static final class Deadline {

        private final AtomicBoolean expired = new AtomicBoolean();
        private final long idleMs;
        private volatile @Nullable ScheduledJob job;
        private volatile long touchedAt;
        private volatile boolean cancelled;

        private Deadline(long idleMs) {
            this.idleMs = idleMs;
            this.touchedAt = Now.millis();
        }

        /** @return whether the deadline fired; how a caller tells its own timeout apart from any other failure */
        public boolean expired() {
            return this.expired.get();
        }

        /**
         * Says the exchange moved: an {@link #idle} deadline then fires only once it stays still for its whole
         * window; a no-op on a {@link #schedule}d one.
         */
        public void touch() {
            this.touchedAt = Now.millis();
        }

        /** @return {@code out}, {@link #touch touching} this deadline on every write */
        public @NonNull OutputStream touching(@NonNull OutputStream out) {
            return new FilterOutputStream(out) {
                @Override
                public void write(int value) throws IOException {
                    touch();
                    this.out.write(value);
                }

                @Override
                public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
                    touch();
                    this.out.write(bytes, offset, length);
                }
            };
        }

        /** Disarms it; a no-op once it fired. */
        public void cancel() {
            this.cancelled = true;
            ScheduledJob armed = this.job;
            if (armed != null) {
                armed.cancel();
            }
        }

        private void arm(@NonNull Runnable onExpiry, long delayMs) {
            this.job = RUNNER.schedule(() -> {
                long still = Now.millis() - this.touchedAt;
                if (this.cancelled) {
                    return;
                }
                if (this.idleMs > 0 && still < this.idleMs) {
                    this.arm(onExpiry, this.idleMs - still);
                    return;
                }
                this.expired.set(true);
                onExpiry.run();
            }, delayMs);
        }
    }

    /** Run {@code onExpiry} once after {@code timeoutMs} unless the returned deadline is cancelled first. */
    public static @NonNull Deadline schedule(@NonNull Runnable onExpiry, long timeoutMs) {
        Deadline deadline = new Deadline(0);
        deadline.arm(onExpiry, timeoutMs);
        return deadline;
    }

    /**
     * Run {@code onExpiry} once the returned deadline has not been {@link Deadline#touch touched} for {@code idleMs},
     * unless it is cancelled first: the bound of an exchange whose length grows with its payload (a dump of many
     * gigabytes), which only a STALL may end.
     *
     * AIDEV-NOTE: a touch only stamps the time; the one armed job re-arms itself for what is left of the window when
     * it finds the exchange moved, so a touch per 64 KiB chunk costs no scheduling.
     */
    public static @NonNull Deadline idle(@NonNull Runnable onExpiry, long idleMs) {
        Deadline deadline = new Deadline(idleMs);
        deadline.arm(onExpiry, idleMs);
        return deadline;
    }

    /**
     * Run {@code sweep} every {@code intervalMs} (first after one interval) until the returned job is cancelled.
     *
     * AIDEV-NOTE: a sweep here only DECIDES what has expired; anything that blocks (an activity-log write, a daemon
     * call) must be handed to its own thread, or it holds a pool thread every interval. A sweep that throws is
     * reported to the uncaught-exception handler and runs again at its next interval.
     */
    public static @NonNull ScheduledJob every(@NonNull Runnable sweep, long intervalMs) {
        return RUNNER.scheduleRepeating(sweep, intervalMs);
    }
}
