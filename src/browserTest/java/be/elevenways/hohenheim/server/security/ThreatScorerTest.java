package be.elevenways.hohenheim.server.security;

import be.elevenways.zenit.common.security.KnownSecurityEvents;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pure windowing/decay/weighting tests for {@link ThreatScorer} with an
 * injected clock (the IpReputationWindowingTest successor). No DB.
 */
class ThreatScorerTest {

    private static final int WINDOW_SECONDS = 300;
    private static final int BAN_THRESHOLD = 25;
    private static final int DECAY_PER_HIT = 2;
    private static final String MISS = "proxy.domain_miss";

    private final AtomicLong now = new AtomicLong(1_000_000_000L);

    private ThreatScorer newScorer() {
        return new ThreatScorer(now::get,
            () -> WINDOW_SECONDS, () -> BAN_THRESHOLD, () -> DECAY_PER_HIT, () -> 1);
    }

    @Test
    void inWindowMissesBanAboveThreshold() {
        ThreatScorer scorer = newScorer();

        for (int i = 0; i < BAN_THRESHOLD + 1; i++) {
            scorer.recordEvent("10.0.0.1", MISS, 1);
            now.addAndGet(1000);
        }

        assertThat(scorer.isOverThreshold("10.0.0.1")).isTrue();
        assertThat(scorer.isOverThreshold("10.0.0.2")).isFalse();
    }

    @Test
    void exactlyAtThresholdIsNotBanned() {
        ThreatScorer scorer = newScorer();

        for (int i = 0; i < BAN_THRESHOLD; i++) {
            scorer.recordEvent("10.0.0.3", MISS, 1);
        }

        assertThat(scorer.isOverThreshold("10.0.0.3")).isFalse();
    }

    @Test
    void outOfWindowMissesExpire() {
        ThreatScorer scorer = newScorer();

        for (int i = 0; i < BAN_THRESHOLD + 5; i++) {
            scorer.recordEvent("10.0.0.4", MISS, 1);
        }
        assertThat(scorer.isOverThreshold("10.0.0.4")).isTrue();

        // Step past the window: the old misses no longer count.
        now.addAndGet((WINDOW_SECONDS + 1) * 1000L);
        assertThat(scorer.isOverThreshold("10.0.0.4")).isFalse();

        // And the score really is windowed, not cumulative.
        int score = scorer.recordEvent("10.0.0.4", MISS, 1);
        assertThat(score).isEqualTo(1);
    }

    @Test
    void hitDecayLiftsABan() {
        ThreatScorer scorer = newScorer();

        for (int i = 0; i < BAN_THRESHOLD + 3; i++) {
            scorer.recordEvent("10.0.0.5", MISS, 1);
        }
        assertThat(scorer.isOverThreshold("10.0.0.5")).isTrue();

        // Each hit forgives DECAY_PER_HIT points; two hits bring 28 down to 24 (< threshold).
        scorer.recordHit("10.0.0.5");
        scorer.recordHit("10.0.0.5");

        assertThat(scorer.isOverThreshold("10.0.0.5")).isFalse();
    }

    @Test
    void hitsForUntrackedIpsAreNoOps() {
        ThreatScorer scorer = newScorer();
        scorer.recordHit("10.0.0.6");
        assertThat(scorer.isOverThreshold("10.0.0.6")).isFalse();
    }

    @Test
    void eventsAreWeightedByType() {
        ThreatScorer scorer = newScorer();

        // auth.lockout weighs 10: three lockouts = 30 points > 25.
        assertThat(scorer.weightOf("auth.lockout")).isEqualTo(10);
        scorer.recordEvent("10.0.1.1", "auth.lockout", 3);
        assertThat(scorer.isOverThreshold("10.0.1.1")).isTrue();

        // auth.login_failed weighs 3, ws.* events 2, unknown types default 1.
        assertThat(scorer.weightOf("auth.login_failed")).isEqualTo(3);
        assertThat(scorer.weightOf("ws.origin_refused")).isEqualTo(2);
        assertThat(scorer.weightOf("something.custom")).isEqualTo(1);
    }

    @Test
    void countMultipliesTheWeight() {
        ThreatScorer scorer = newScorer();
        int score = scorer.recordEvent("10.0.1.2", "auth.login_failed", 4);
        assertThat(score).isEqualTo(12);
        assertThat(scorer.isOverThreshold("10.0.1.2")).isFalse();
    }

    @Test
    void crossingTheThresholdFiresTheAutoBanTrigger() {
        ThreatScorer scorer = newScorer();
        List<String> banned = new ArrayList<>();
        scorer.setAutoBanTrigger(crossing ->
            banned.add(crossing.ip() + "|" + crossing.type()));

        for (int i = 0; i < BAN_THRESHOLD; i++) {
            scorer.recordEvent("10.0.2.1", MISS, 1);
        }
        assertThat(banned).isEmpty();

        scorer.recordEvent("10.0.2.1", MISS, 1);
        assertThat(banned).contains("10.0.2.1|" + MISS);
    }

    /**
     * The trigger carries the ban's evidence: how many events of the tipping type fell inside the window, which is
     * what the ban's reason says in words. Events, not points, and a forgiving hit forgives points only.
     */
    @Test
    void theTriggerCountsTheTippingEventsNotThePoints() {
        ThreatScorer scorer = newScorer();
        List<String> fired = new ArrayList<>();
        scorer.setAutoBanTrigger(crossing -> fired.add(crossing.type() + "|" + crossing.events()));

        // 1. A domain-miss sweep crosses the threshold at its 26th miss: 26 events of weight 1.
        for (int i = 0; i < BAN_THRESHOLD + 1; i++) {
            scorer.recordEvent("10.0.9.1", MISS, 1);
        }
        assertThat(fired).as("step 1: the sweep's 26 misses are its evidence").containsExactly(MISS + "|26");

        // 2. A weighted type (a failed login weighs 3) crosses at its 9th event: 27 points, 9 events.
        fired.clear();
        for (int i = 0; i < 9; i++) {
            scorer.recordEvent("10.0.9.2", SecurityEventTypes.AUTH_LOGIN_FAILED, 1);
        }
        assertThat(fired).as("step 2: nine failed sign-ins, not 27 points")
            .containsExactly(SecurityEventTypes.AUTH_LOGIN_FAILED + "|9");

        // 3. A counted report stands for that many events, and only the tipping type is counted.
        fired.clear();
        scorer.recordEvent("10.0.9.3", SecurityEventTypes.CSRF_FAILURE, 1);
        scorer.recordEvent("10.0.9.3", MISS, 24);
        assertThat(fired).as("step 3: the 24 misses that tipped it, not the CSRF failure before them")
            .containsExactly(MISS + "|24");

        // 4. Forgiveness lowers the score, never the events already set off: the next miss after two forgiving hits
        //    still names every miss in the window.
        fired.clear();
        ThreatScorer forgiving = newScorer();
        forgiving.setAutoBanTrigger(crossing -> fired.add(crossing.type() + "|" + crossing.events()));
        for (int i = 0; i < BAN_THRESHOLD; i++) {
            forgiving.recordEvent("10.0.9.4", MISS, 1);
        }
        forgiving.recordHit("10.0.9.4");
        for (int i = 0; i < DECAY_PER_HIT + 1; i++) {
            forgiving.recordEvent("10.0.9.4", MISS, 1);
        }
        assertThat(fired).as("step 4: the crossing after a forgiving hit counts all 28 misses")
            .containsExactly(MISS + "|28");
    }

    /** Who may be behind a crossing: mostly what only a program does, or sign-ins faster than a person types. */
    @Test
    void aCrossingSaysWhetherAPersonCouldHaveDoneIt() {
        ThreatScorer scorer = newScorer();
        List<ThreatScorer.Crossing> crossed = new ArrayList<>();
        scorer.setAutoBanTrigger(crossed::add);

        // 1. Nine sign-ins that failed ten seconds apart: somebody who forgot a password.
        this.fail(scorer, "10.0.8.1", SecurityEventTypes.SITE_LOGIN_FAILED, 9, 10_000);
        this.requireLast(crossed, "step 1", BanLadder.Suspect.PERHAPS_A_PERSON, false);

        // 2. Exactly three seconds apart may still be typed; under three is not.
        this.fail(scorer, "10.0.8.2", SecurityEventTypes.AUTH_LOGIN_FAILED, 9, 3_000);
        this.requireLast(crossed, "step 2: three seconds", BanLadder.Suspect.PERHAPS_A_PERSON, false);
        this.fail(scorer, "10.0.8.3", SecurityEventTypes.AUTH_LOGIN_FAILED, 9, 2_900);
        this.requireLast(crossed, "step 2: under three", BanLadder.Suspect.PROGRAM, true);

        // 3. Four fast failures say nothing of a speed yet: a lockout and rate limits tip them as a person's.
        this.fail(scorer, "10.0.8.4", SecurityEventTypes.AUTH_LOGIN_FAILED, 4, 100);
        scorer.recordEvent("10.0.8.4", SecurityEventTypes.AUTH_LOCKOUT, 1);
        scorer.recordEvent("10.0.8.4", SecurityEventTypes.RATE_LIMITED, 4);
        this.requireLast(crossed, "step 3", BanLadder.Suspect.PERHAPS_A_PERSON, false);

        // 4. SSH passwords and keys are never judged by speed: a file program tries a wrong saved one by itself.
        this.fail(scorer, "10.0.8.5", SecurityEventTypes.SSH_PASSWORD_FAILED, 9, 100);
        this.requireLast(crossed, "step 4", BanLadder.Suspect.PERHAPS_A_PERSON, false);

        // 5. A program's points must be more than half of the score: two probes beside six slow failures are exactly
        //    half, a third probe is more.
        this.fail(scorer, "10.0.8.6", SecurityEventTypes.SITE_LOGIN_FAILED, 6, 10_000);
        scorer.recordEvent("10.0.8.6", SecurityEventTypes.PROBE, 2);
        this.requireLast(crossed, "step 5: half", BanLadder.Suspect.PERHAPS_A_PERSON, false);
        scorer.recordEvent("10.0.8.6", SecurityEventTypes.PROBE, 1);
        this.requireLast(crossed, "step 5: more than half", BanLadder.Suspect.PROGRAM, false);

        // 6. Four unknown SSH names, each with its wrong password, are a program's; a mistyped name and then wrong
        //    passwords of the right one are not.
        for (int name = 0; name < 4; name++) {
            this.fail(scorer, "10.0.8.8", SecurityEventTypes.SSH_INVALID_USER, 1, 10_000);
            this.fail(scorer, "10.0.8.8", SecurityEventTypes.SSH_PASSWORD_FAILED, 1, 10_000);
        }
        this.requireLast(crossed, "step 6: names guessed", BanLadder.Suspect.PROGRAM, false);
        this.fail(scorer, "10.0.8.9", SecurityEventTypes.SSH_INVALID_USER, 1, 10_000);
        this.fail(scorer, "10.0.8.9", SecurityEventTypes.SSH_PASSWORD_FAILED, 8, 10_000);
        this.requireLast(crossed, "step 6: one name mistyped", BanLadder.Suspect.PERHAPS_A_PERSON, false);

        // 7. This server's own verdict is worth nothing here.
        scorer.recordEvent("10.0.8.7", SecurityEventTypes.ATTACKER_BANNED, Map.of());
        assertThat(scorer.scoreOf("10.0.8.7")).as("step 7").isZero();
    }

    private void fail(ThreatScorer scorer, String ip, String type, int times, long apartMs) {
        for (int i = 0; i < times; i++) {
            now.addAndGet(apartMs);
            scorer.recordEvent(ip, type, 1);
        }
    }

    private void requireLast(List<ThreatScorer.Crossing> crossed, String step, BanLadder.Suspect suspect,
                             boolean fast) {
        assertThat(crossed).as(step).isNotEmpty();
        assertThat(crossed.getLast().suspect()).as(step).isEqualTo(suspect);
        assertThat(crossed.getLast().fast()).as("%s: faster than a person types", step).isEqualTo(fast);
        crossed.clear();
    }

    @Test
    void v6AddressesScoreAsTheirSlash64() {
        ThreatScorer scorer = newScorer();
        List<String> banned = new ArrayList<>();
        scorer.setAutoBanTrigger(crossing -> banned.add(crossing.ip()));

        // Rotating addresses inside ONE /64 accumulate on a single actor key.
        for (int i = 0; i < BAN_THRESHOLD + 1; i++) {
            scorer.recordEvent("2001:db8:1:2::" + Integer.toHexString(i + 1), MISS, 1);
        }

        assertThat(banned).containsExactly("2001:db8:1:2::/64");
        assertThat(scorer.isOverThreshold("2001:db8:1:2::abcd")).isTrue();
        // A neighboring /64 is a different actor.
        assertThat(scorer.isOverThreshold("2001:db8:1:3::1")).isFalse();

        // Hits from any address in the /64 decay the shared score.
        scorer.recordHit("2001:db8:1:2::ffff");
        assertThat(scorer.isOverThreshold("2001:db8:1:2::5")).isFalse();
    }

    @Test
    void hugeCountsAreCappedByTheRingBuffer() {
        ThreatScorer scorer = newScorer();
        // A million LOCAL occurrences must neither hang nor overflow: capacity caps the events counted.
        int score = scorer.recordEvent("10.0.3.1", "auth.lockout", 1_000_000);
        assertThat(score).isEqualTo(Math.max(64, BAN_THRESHOLD * 2) * scorer.weightOf("auth.lockout"));
        assertThat(scorer.isOverThreshold("10.0.3.1")).isTrue();
    }

    /** A flood of new addresses pushes out the actors that went quiet, never the one still scoring. */
    @Test
    void aFullTableForgetsTheActorsThatScoredLongestAgo() {
        ThreatScorer scorer = newScorer();

        // 1. Two scanners score, then as many other actors as the table still holds, a millisecond apart and all well
        //    inside the window; the first scanner scores on halfway.
        scorer.recordEvent("198.51.100.1", MISS, 5);
        scorer.recordEvent("198.51.100.2", MISS, 5);
        for (int i = 0; i < ThreatScorer.MAX_ENTRIES - 2; i++) {
            now.incrementAndGet();
            if (i == ThreatScorer.MAX_ENTRIES / 2) {
                scorer.recordEvent("198.51.100.1", MISS, 5);
            }
            scorer.recordEvent("10." + (i >> 16) + "." + ((i >> 8) & 255) + "." + (i & 255), MISS, 1);
        }
        assertThat(scorer.scoreOf("198.51.100.2")).as("step 1: a full table forgets nobody").isEqualTo(5);

        // 2. One actor more: the scanner that went quiet is gone though its points were fresh, with the tenth that
        //    scored longest ago; the one that scored on stands, as does the newest.
        now.incrementAndGet();
        scorer.recordEvent("198.51.100.3", MISS, 1);
        assertThat(scorer.scoreOf("198.51.100.2")).as("step 2: quiet since the start").isZero();
        assertThat(scorer.scoreOf("10.0.7.0")).as("step 2: an actor of the oldest tenth").isZero();
        assertThat(scorer.scoreOf("10.0.8.0")).as("step 2: one just past it").isEqualTo(1);
        assertThat(scorer.scoreOf("198.51.100.1")).as("step 2: scored on halfway").isEqualTo(10);
        assertThat(scorer.scoreOf("198.51.100.3")).as("step 2: the actor that filled the table").isEqualTo(1);
    }

    @Test
    void localEventsKeepFullWeightSemantics() {
        ThreatScorer scorer = newScorer();
        // 3 local lockouts = 30 points in ONE call (no per-event cap locally).
        int score = scorer.recordEvent("10.0.5.3", "auth.lockout", 3);
        assertThat(score).isEqualTo(30);
        assertThat(scorer.isOverThreshold("10.0.5.3")).isTrue();
    }

    /**
     * The DRIFT GUARD: zenit owns the event-type vocabulary, this class owns what each
     * type is worth, and a type that gains no verdict here silently scores the default
     * weight -- a scoring decision nobody made, invisible until an attack does not add up.
     */
    @Test
    void everyKnownSecurityEventTypeCarriesADeliberateVerdict() {
        // 1. Touch the classes that DECLARE types into the registry: hohenheim's own
        //    (proxy.domain_miss) and the positive classification (auth.login_succeeded).
        //    Without this the registry could hold only zenit's static-block entries.
        HohenheimSecurity.scorer();
        assertThat(SecurityEventClassification.isPositive(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED))
            .as("step 1: the positive classification is loaded")
            .isTrue();

        // 2. The vocabulary is not empty, so step 3 is a real claim rather than a walk
        //    over nothing.
        List<String> known = KnownSecurityEvents.all();
        assertThat(known)
            .as("step 2: zenit's known vocabulary reaches this test")
            .contains(SecurityEventTypes.AUTH_LOGIN_FAILED, SecurityEventTypes.DOMAIN_MISS)
            .hasSizeGreaterThanOrEqualTo(8);

        // 3. THE CLAIM: every known type is weighted, ws.-ruled, declared default, or
        //    positive. A new type in zenit lands here as a failure naming itself.
        List<String> unclassified = new ArrayList<>();
        for (String type : known) {
            if (!ThreatScorer.isClassified(type)) {
                unclassified.add(type);
            }
        }
        assertThat(unclassified)
            .as("step 3: these security event types have no scoring verdict -- give each"
                + " one a weight in ThreatScorer.EVENT_WEIGHTS, declare it in"
                + " DEFAULT_WEIGHTED with the reason, or classify it positive in"
                + " SecurityEventClassification")
            .isEmpty();

        // 4. And classification is not a rubber stamp: an event type nobody has ever
        //    declared is UNclassified, which is what makes step 3 able to fail.
        assertThat(ThreatScorer.isClassified("app.some_future_event"))
            .as("step 4: an undeclared type is unclassified, so the guard has teeth")
            .isFalse();

        // 5. The weights themselves still answer, and the ws. rule still covers both
        //    handshake refusals without either being listed by name.
        ThreatScorer scorer = newScorer();
        assertThat(scorer.weightOf(SecurityEventTypes.AUTH_LOCKOUT))
            .as("step 5: a lockout stays the heaviest single event").isEqualTo(10);
        assertThat(scorer.weightOf(SecurityEventTypes.WS_ORIGIN_REFUSED))
            .as("step 5: ws.origin_refused rides the ws. rule").isEqualTo(2);
        assertThat(scorer.weightOf(SecurityEventTypes.WS_AUTH_REFUSED))
            .as("step 5: ws.auth_refused rides the same rule").isEqualTo(2);

        // 5b. What a served site's answers are worth: the third probe, the ninth refused sign-in and the thirteenth
        //     untold one cross a threshold of 25, each one before it does not.
        assertThat(List.of(scorer.weightOf(SecurityEventTypes.PROBE),
            scorer.weightOf(SecurityEventTypes.SITE_LOGIN_FAILED),
            scorer.weightOf(SecurityEventTypes.SITE_LOGIN_ATTEMPT)))
            .as("step 5b: probe, refused sign-in, untold sign-in").containsExactly(9, 3, 2);

        // 6. A permission refusal is an authenticated, accountable actor: the lightest
        //    weight there is, never the operator-tunable default (raised to 5 here).
        ThreatScorer raisedDefault = new ThreatScorer(now::get,
            () -> WINDOW_SECONDS, () -> BAN_THRESHOLD, () -> DECAY_PER_HIT, () -> 5);
        assertThat(raisedDefault.weightOf(SecurityEventTypes.PERMISSION_DENIED))
            .as("step 6: http.permission_denied keeps its explicit weight of 1 under a raised default")
            .isEqualTo(1);
    }

    @Test
    void aPageLoadForgivesUnknownNamesButNeverASignalOfAServedSite() {
        ThreatScorer scorer = newScorer();
        String guesser = "198.51.100.31";
        String person = "198.51.100.32";
        Map<String, String> shop = Map.of(ThreatScorer.SITE_DETAIL, "shop.example");
        Map<String, String> blog = Map.of(ThreatScorer.SITE_DETAIL, "blog.example");

        // 1. A guesser loading a page after every guess keeps every point.
        for (int guess = 0; guess < 9; guess++) {
            scorer.recordEvent(guesser, SecurityEventTypes.SITE_LOGIN_FAILED, shop);
            scorer.recordHit(guesser);
        }
        assertThat(scorer.scoreOf(guesser)).as("step 1").isEqualTo(27);

        // 2. A sign-in the site accepts forgives that visitor's own failed ones there, not those at another site.
        for (int wrong = 0; wrong < 3; wrong++) scorer.recordEvent(person, SecurityEventTypes.SITE_LOGIN_FAILED, shop);
        scorer.recordEvent(person, SecurityEventTypes.SITE_LOGIN_FAILED, blog);
        HohenheimSecurity.acceptLocalEvent(new SecurityEvent(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED, person,
            now.get(), shop), scorer);
        assertThat(scorer.scoreOf(person)).as("step 2: only the blog's stands").isEqualTo(3);

        // 3. Probes stand; unknown names are forgiven as before, and a flood of forgiven ones pushes no probe out.
        scorer.recordEvent(person, SecurityEventTypes.PROBE, shop);
        for (int miss = 0; miss < 200; miss++) {
            scorer.recordMiss(person, "nobody-" + miss + ".example");
            scorer.recordHit(person);
        }
        assertThat(scorer.scoreOf(person)).as("step 3").isEqualTo(12);
    }
}
