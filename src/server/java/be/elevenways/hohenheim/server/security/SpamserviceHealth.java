package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sustained-outage detector for the spamservice integration: every fail-open
 * seam (reputation lookups, report provisioning) records its outcome here,
 * and SUSTAINED failure (>= {@value #FAILURE_COUNT_THRESHOLD} consecutive
 * failures spanning >= 5 minutes) produces exactly ONE outage notification;
 * the first success afterwards produces exactly ONE recovery notification.
 * A service that answers most questions and leaves many without an answer
 * never fails in a row: a tenth of at least {@value #SHARE_MIN} within
 * {@value #SHARE_MINUTES} minutes is told once too, and that it is over once
 * no more than a twentieth is left.
 * Transient blips stay silent -- this exists to make silent degradation loud,
 * not to stream noise.
 */
public final class SpamserviceHealth {

    public static final SpamserviceHealth INSTANCE = new SpamserviceHealth();

    // Swappable handle so tests can observe the seams' wiring.
    private static volatile SpamserviceHealth active = INSTANCE;

    static final int FAILURE_COUNT_THRESHOLD = 5;
    static final long FAILURE_SPAN_MS = 5 * 60_000;

    // The refusals of December 2026 were 13% of all look-ups, in every minute; a quiet server's few look-ups say
    // nothing, and neither does a service that was away for a few minutes and is back (a release, a restart).
    static final int SHARE_MINUTES = 15;
    static final int SHARE_MIN = 100;
    static final int SHARE_PERCENT = 10;
    static final int SHARE_OVER_PERCENT = 5;
    /** In how many of the minutes questions must have stayed without an answer before a person is told of it. */
    static final int SHARE_BAD_MINUTES = 5;

    private final LongSupplier clock;
    private final SecurityNotifier notifier;
    /** Whether this Hohenheim releases its own spam service now, which leaves questions unanswered by itself. */
    private final BooleanSupplier releasing;

    private final Object lock = new Object();
    private final Map<String, CapabilityState> capabilities = new LinkedHashMap<>();

    private SpamserviceHealth() {
        this(Now::millis, SecurityNotifier.ALERTS, SpamserviceApp::isOwnBeingReleased);
    }

    /** Test constructor: inject the clock and the notification sink. */
    SpamserviceHealth(@NonNull LongSupplier clock, @NonNull SecurityNotifier notifier) {
        this(clock, notifier, () -> false);
    }

    SpamserviceHealth(@NonNull LongSupplier clock, @NonNull SecurityNotifier notifier,
                      @NonNull BooleanSupplier releasing) {
        this.clock = clock;
        this.notifier = notifier;
        this.releasing = releasing;
    }

    /** The detector the fail-open seams report into. */
    public static @NonNull SpamserviceHealth active() {
        return active;
    }

    /** Test seam: replace the active detector (null restores the real one). */
    static void setActive(@Nullable SpamserviceHealth replacement) {
        active = replacement != null ? replacement : INSTANCE;
    }

    /**
     * Record one failed spamservice interaction.
     *
     * @param source which seam failed (e.g. "reputation lookup", "report provisioning")
     */
    public void recordFailure(@NonNull String source, @Nullable String detail) {
        boolean notifyOutage = false;
        boolean notifyShare = false;
        long percent = 0;
        long spanMs = 0;
        synchronized (this.lock) {
            CapabilityState state = this.capabilities.computeIfAbsent(source, ignored -> new CapabilityState());
            long now = this.clock.getAsLong();
            if (state.consecutiveFailures == 0) {
                state.firstFailureAtMs = now;
            }
            state.consecutiveFailures++;
            state.count(now, 0, 1);
            boolean outage = !state.outageNotified && state.consecutiveFailures >= FAILURE_COUNT_THRESHOLD
                && now - state.firstFailureAtMs >= FAILURE_SPAN_MS;
            // A run of failures is an outage under way, told as one: never first as a share and then once more.
            boolean share = !outage && state.consecutiveFailures < FAILURE_COUNT_THRESHOLD
                && !state.outageNotified && !state.shareNotified && state.asked() >= SHARE_MIN
                && state.badMinutes() >= SHARE_BAD_MINUTES
                && state.unanswered() * 100 >= SHARE_PERCENT * state.asked();
            if ((outage || share) && this.isReleasing()) {
                // Away because we release it: only what comes after this counts.
                state.minutes.clear();
                state.consecutiveFailures = 0;
            } else if (outage) {
                state.outageNotified = true;
                notifyOutage = true;
                spanMs = now - state.firstFailureAtMs;
            } else if (share) {
                state.shareNotified = true;
                notifyShare = true;
                percent = 100 * state.unanswered() / state.asked();
            }
        }
        if (notifyShare) {
            notify(NotificationEvents.SPAMSERVICE_OUTAGE, HohenheimMicrocopy.ALERT.of("spamservice_share_subject"),
                HohenheimMicrocopy.ALERT.of("spamservice_share_body").withArg("percent", percent)
                    .withArg("minutes", SHARE_MINUTES).withArg("source", source)
                    .withArg("detail", detail != null ? detail : "-"));
        }
        if (notifyOutage) {
            notify(NotificationEvents.SPAMSERVICE_OUTAGE, HohenheimMicrocopy.ALERT.of("spamservice_outage_subject"),
                HohenheimMicrocopy.ALERT.of("spamservice_outage_body").withArg("minutes", spanMs / 60_000)
                    .withArg("source", source)
                    .withArg("detail", detail != null ? detail : "-"));
        }
    }

    /** Counts questions that were due and not asked, as the service had just left another without an answer. */
    void recordNotAsked(@NonNull String source, int questions) {
        if (questions > 0) {
            synchronized (this.lock) {
                this.capabilities.computeIfAbsent(source, ignored -> new CapabilityState())
                    .count(this.clock.getAsLong(), 0, questions);
            }
        }
    }

    /** Record one successful spamservice interaction; ends a notified outage. */
    public void recordSuccess(@NonNull String source) {
        boolean notifyRecovery = false;
        synchronized (this.lock) {
            CapabilityState state = this.capabilities.computeIfAbsent(source, ignored -> new CapabilityState());
            state.count(this.clock.getAsLong(), 1, 0);
            if (state.outageNotified) {
                notifyRecovery = true;
                // What the outage left without an answer was told; only what comes after it counts from here.
                state.minutes.clear();
            }
            if (state.shareNotified && (state.outageNotified
                    || state.unanswered() * 100 <= SHARE_OVER_PERCENT * state.asked())) {
                notifyRecovery = true;
                state.shareNotified = false;
            }
            state.consecutiveFailures = 0;
            state.firstFailureAtMs = 0;
            state.outageNotified = false;
        }
        if (notifyRecovery) {
            notify(NotificationEvents.SPAMSERVICE_RECOVERED,
                HohenheimMicrocopy.ALERT.of("spamservice_recovered_subject"),
                HohenheimMicrocopy.ALERT.of("spamservice_recovered_body").withArg("source", source));
        }
    }

    /** @return whether we release the service now; an answer that fails is none, and never breaks the fail-open seams */
    private boolean isReleasing() {
        try {
            return this.releasing.getAsBoolean();
        } catch (RuntimeException unread) {
            Blast.log("SECURITY: could not read whether the spam service is being released -", unread.getMessage());
            return false;
        }
    }

    private void notify(@NonNull NotificationEvents event, @NonNull Microcopy subject, @NonNull Microcopy message) {
        try {
            this.notifier.send(event, subject, message);
        } catch (RuntimeException e) {
            // A broken notification channel must never break the fail-open seams.
            Blast.log("SECURITY: could not send", event, "notification -", e.getMessage());
        }
    }

    /** Test seam: forget all outage state. */
    void resetForTests() {
        synchronized (this.lock) {
            this.capabilities.clear();
        }
    }

    private static final class CapabilityState {
        private long consecutiveFailures;
        private long firstFailureAtMs;
        private boolean outageNotified;
        private boolean shareNotified;

        /** The questions of the last {@link #SHARE_MINUTES} minutes, one entry a minute, the oldest first. */
        private final ArrayDeque<long[]> minutes = new ArrayDeque<>();

        private void count(long now, int answered, int unanswered) {
            long minute = Math.floorDiv(now, 60_000L);
            while (!this.minutes.isEmpty() && this.minutes.peekFirst()[0] <= minute - SHARE_MINUTES) {
                this.minutes.removeFirst();
            }
            if (this.minutes.isEmpty() || this.minutes.peekLast()[0] != minute) {
                this.minutes.addLast(new long[] {minute, 0, 0});
            }
            this.minutes.peekLast()[1] += answered;
            this.minutes.peekLast()[2] += unanswered;
        }

        private long asked() {
            return this.minutes.stream().mapToLong(one -> one[1] + one[2]).sum();
        }

        private long unanswered() {
            return this.minutes.stream().mapToLong(one -> one[2]).sum();
        }

        private long badMinutes() {
            return this.minutes.stream().filter(one -> one[2] > 0).count();
        }
    }
}
