package be.elevenways.hohenheim.server.security;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pure outage-detector tests with an injected clock and recording notifier:
 * transient failures stay silent, sustained failure notifies exactly once,
 * and recovery notifies exactly once.
 */
class SpamserviceHealthTest {

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final List<String> sent = new ArrayList<>();

    private SpamserviceHealth newHealth() {
        return new SpamserviceHealth(now::get,
            (event, subject, message) -> sent.add(event.token()));
    }

    @Test
    void aSingleTransientFailureStaysSilent() {
        SpamserviceHealth health = newHealth();
        health.recordFailure("reputation lookup", "timeout");
        health.recordSuccess("reputation lookup");
        assertThat(sent).isEmpty();
    }

    @Test
    void manyFailuresWithinAShortSpanStaySilent() {
        SpamserviceHealth health = newHealth();
        // 20 consecutive failures, but all within one minute: not sustained yet.
        for (int i = 0; i < 20; i++) {
            health.recordFailure("reputation lookup", "down");
            now.addAndGet(3_000);
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void fewFailuresSpanningLongStaySilent() {
        SpamserviceHealth health = newHealth();
        // Only 3 failures, even over 30 minutes: below the count threshold.
        for (int i = 0; i < 3; i++) {
            health.recordFailure("reputation lookup", "down");
            now.addAndGet(10 * 60_000);
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void sustainedFailureNotifiesOnceAndRecoveryNotifiesOnce() {
        SpamserviceHealth health = newHealth();

        // 5+ consecutive failures spanning 5+ minutes: exactly ONE outage notification.
        for (int i = 0; i < 10; i++) {
            health.recordFailure("reputation lookup", "connection refused");
            now.addAndGet(90_000);
        }
        assertThat(sent).containsExactly("spamservice_outage");

        // A different capability owns an independent outage window.
        for (int i = 0; i < 10; i++) {
            health.recordFailure("report provisioning", "still down");
            now.addAndGet(90_000);
        }
        assertThat(sent).containsExactly("spamservice_outage", "spamservice_outage");

        // Recovery is capability-specific too.
        health.recordSuccess("reputation lookup");
        assertThat(sent).containsExactly("spamservice_outage", "spamservice_outage", "spamservice_recovered");

        // More successes stay silent.
        health.recordSuccess("reputation lookup");
        health.recordSuccess("reputation lookup");
        assertThat(sent).containsExactly("spamservice_outage", "spamservice_outage", "spamservice_recovered");
        health.recordSuccess("report provisioning");
        assertThat(sent).containsExactly("spamservice_outage", "spamservice_outage",
            "spamservice_recovered", "spamservice_recovered");
    }

    @Test
    void aSuccessResetsTheConsecutiveWindow() {
        SpamserviceHealth health = newHealth();
        for (int i = 0; i < 4; i++) {
            health.recordFailure("reputation lookup", "down");
            now.addAndGet(2 * 60_000);
        }
        health.recordSuccess("reputation lookup");
        // The next failures start a fresh window: 4 more (below 5) stay silent
        // even though 8 failures happened over 16+ minutes in total.
        for (int i = 0; i < 4; i++) {
            health.recordFailure("reputation lookup", "down");
            now.addAndGet(2 * 60_000);
        }
        assertThat(sent).isEmpty();

        // And a fifth failure past the span DOES notify.
        health.recordFailure("reputation lookup", "down");
        assertThat(sent).containsExactly("spamservice_outage");
    }

    @Test
    void successInOneCapabilityDoesNotMaskAnotherCapabilityOutage() {
        SpamserviceHealth health = newHealth();
        for (int i = 0; i < 5; i++) {
            health.recordFailure("report provisioning", "down");
            health.recordSuccess("reputation lookup");
            now.addAndGet(90_000);
        }
        assertThat(sent).containsExactly("spamservice_outage");

        health.recordSuccess("reputation lookup");
        assertThat(sent).containsExactly("spamservice_outage");
        health.recordSuccess("report provisioning");
        assertThat(sent).containsExactly("spamservice_outage", "spamservice_recovered");
    }

    @Test
    void aBrokenNotifierNeverThrowsIntoTheFailOpenSeams() {
        SpamserviceHealth health = new SpamserviceHealth(now::get,
            (event, subject, message) -> {
                throw new IllegalStateException("channel broken");
            });
        for (int i = 0; i < 10; i++) {
            health.recordFailure("reputation lookup", "down");
            now.addAndGet(90_000);
        }
        health.recordSuccess("reputation lookup");
        // Reaching here without an exception is the assertion.
    }

    @Test
    void aServiceThatLeavesATenthUnansweredIsToldOnceAndThatItIsOverOnce() {
        SpamserviceHealth health = newHealth();
        // 1. Nine of 99 unanswered, never two in a row: too few questions to say anything.
        ask(health, 90, 9);
        assertThat(sent).as("step 1").isEmpty();
        // 2. Well over a tenth, but in four minutes alone: a service that was away for a moment.
        for (int minute = 0; minute < 3; minute++) {
            now.addAndGet(60_000);
            ask(health, 10, 5);
        }
        assertThat(sent).as("step 2").isEmpty();
        // 3. In the fifth minute still: told, once.
        now.addAndGet(60_000);
        ask(health, 10, 5);
        assertThat(sent).as("step 3").containsExactly("spamservice_outage");
        ask(health, 10, 5);
        assertThat(sent).as("step 3: once").hasSize(1);
        // 4. Over once at most a twentieth of the last fifteen minutes is left without an answer.
        ask(health, 400, 0);
        assertThat(sent).as("step 4: 34 of 574 is over a twentieth").hasSize(1);
        ask(health, 140, 0);
        assertThat(sent).as("step 4").containsExactly("spamservice_outage", "spamservice_recovered");
        // 5. Questions nobody was asked count as unanswered ones; what is older than fifteen minutes does not.
        now.addAndGet(16 * 60_000);
        ask(health, 95, 0);
        for (int minute = 0; minute < 4; minute++) {
            health.recordNotAsked("reputation lookup", 5);
            now.addAndGet(60_000);
        }
        ask(health, 1, 1);
        assertThat(sent).as("step 5").hasSize(3).last().isEqualTo("spamservice_outage");
    }

    @Test
    void aServiceWeReleaseOurselvesIsNoOutageAndOneThatStaysAwayAfterItIs() {
        AtomicBoolean releasing = new AtomicBoolean(true);
        SpamserviceHealth health = new SpamserviceHealth(now::get,
            (event, subject, message) -> sent.add(event.token()), releasing::get);
        // 1. Ten minutes without an answer while we release it: nobody is told.
        for (int minute = 0; minute < 10; minute++) {
            ask(health, 0, 20);
            now.addAndGet(60_000);
        }
        assertThat(sent).as("step 1").isEmpty();
        // 2. The release is over and it stays away: told, once.
        releasing.set(false);
        for (int minute = 0; minute < 11; minute++) {
            ask(health, 0, 20);
            now.addAndGet(60_000);
        }
        assertThat(sent).as("step 2").containsExactly("spamservice_outage");
    }

    /** Asks in turns, so no two questions in a row stay unanswered where some are answered. */
    private static void ask(SpamserviceHealth health, int answered, int unanswered) {
        for (int i = 0; i < Math.max(answered, unanswered); i++) {
            if (i < unanswered) {
                health.recordFailure("reputation lookup", "429");
            }
            if (i < answered) {
                health.recordSuccess("reputation lookup");
            }
        }
    }
}
