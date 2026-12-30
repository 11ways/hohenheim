package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Reputation-informed banning: IPs that pass the proxy's ban check, at a web request or at a TCP connection relayed
 * unread to an app, are looked up (ASYNC, off the request path, throttled per IP) against Hohenheim's managed
 * Spamservice runtime, and banned when the weighted net behavioral event
 * counts (a probe weighs more, {@link ReputationScore}) across
 * {@code security.reputation_ban_event_categories} reach
 * {@code security.reputation_ban_threshold}. Dataset risk flags
 * (vpn/hosting/tor/proxy) are NEVER a ban signal -- only what trusted clients
 * actually reported counts. Fail-open by contract: a null reputation (down,
 * slow, unknown IP) does nothing, and an unavailable manager disables the feature
 * with near-zero request-path overhead. The ban itself goes through
 * {@link BanService#autoBan}, so every guard (never_ban, own/private IPs,
 * enforcement toggle) still applies and the ban row stays auditable -- for a
 * v6 actor that means the whole /64 (spamservice rolls reputation up per /64
 * server-side, BanService normalizes the ban target). Positive events offset
 * negative events only within the same category using
 * {@code security.reputation_positive_event_weight}; sustained lookup failure
 * reports into {@link SpamserviceHealth}. What the same answer says of the address itself (a verified crawler, its
 * network, its country) is kept for the limits ({@link VisitorFacts}), whether reputation bans are on or not.
 */
public final class ReputationBanPolicy {

    public static final ReputationBanPolicy INSTANCE = new ReputationBanPolicy();

    private static final long SETTINGS_TTL_MS = 10_000;
    /**
     * Per-actor recheck throttle: v4 uses the address and v6 uses its /64; the client's TTL cache makes repeat lookups
     * cheap, but without this every request would still queue a job.
     */
    private static final long RECHECK_TTL_MS = 60_000;

    /**
     * How long a question that got no answer waits, the visitor's own and all of them alike.
     *
     * AIDEV-NOTE: no answer says nothing of the visitor, so he is asked about again at his next request once this
     * passed, never let through for a minute. The wait of all grows with each question in a row left unanswered, so a
     * spam service that is down gets one question at a time.
     */
    private static final Backoff ASK_AGAIN = Backoff.exponential(Duration.ofSeconds(1), 2, Duration.ofMinutes(1))
        .honouringUpTo(Duration.ofMinutes(5));

    /** What {@link SpamserviceHealth} calls these questions. */
    private static final String HEALTH_CAPABILITY = "reputation lookup";
    static final int MAX_TRACKED = 50_000;

    /**
     * Reputation lookup seam (the real one is {@link SpamserviceClient#requireReputation}): null, or a
     * {@link SpamserviceApiException}, for no answer.
     */
    interface ReputationLookup {
        @Nullable Reputation lookup(@NonNull String ip);
    }

    /**
     * Ban seam: receives the IP, the score that reached the threshold, who may be behind it and over how long the
     * shared database counted the reports, the newest of them with it.
     */
    interface BanSink {
        void ban(@NonNull String ip, @NonNull ReputationScore score, BanLadder.@NonNull Suspect suspect,
                 BanService.@NonNull Reports reports);

        /** Bans the address over another server's verdict on what it did at SSH there. */
        default void banFromSsh(@NonNull String ip, BanService.@NonNull Reports reports) {
        }
    }

    /**
     * When an actor may be asked about again.
     *
     * @param unanswered how many questions about it in a row got no answer
     */
    private record Asked(long again, int unanswered) {
    }

    private final LongSupplier clock;
    private final Supplier<Boolean> availabilitySource;
    private final Supplier<SpamserviceClient> clientSource;
    private final Supplier<String> categoriesSource;
    private final Supplier<Integer> thresholdSource;
    private final Supplier<Integer> positiveWeightSource;
    private final @Nullable ReputationLookup lookupOverride;
    private final BanSink banSink;
    private final Consumer<Runnable> executor;

    /** Whether a spam service can be asked, read with the settings. */
    private volatile boolean available;

    // Settings snapshot, refreshed at most every SETTINGS_TTL_MS.
    private volatile long settingsReadAt = 0;
    private volatile ReputationScore.Settings settings =
        new ReputationScore.Settings(Set.of(), 25, 10, false);

    private final ConcurrentHashMap<String, Asked> recentlyChecked = new ConcurrentHashMap<>();

    // AIDEV-NOTE: ONE named daemon platform thread (a serial lane, named exactly
    // "reputation-lookup") runs the lookups in order. Each lookup can block up to the
    // client's 10s HTTP timeout, so a thread-per-lookup executor would mint unbounded
    // blocked threads under a flood; and blocking HTTP on a virtual thread risks carrier
    // pinning (see the deleted process lane's pump-thread incident) -- a single platform
    // thread is correct. At most LOOKUP_QUEUE_CAPACITY wait; overflow DROPS the lookup:
    // reputation banning is fail-open by contract, a missed lookup only delays a ban.
    // Lookups run on a DETACHED lane: they are the system's reaction, never the requester's action.
    private static final int LOOKUP_QUEUE_CAPACITY = 256;
    private static final long DROP_LOG_THROTTLE_MS = 60_000;
    private final JobRunner lookups = JobRunner.createDaemonSerial("reputation-lookup",
        JobRunner.CallerContext.DETACHED);
    private final AtomicInteger pendingLookups = new AtomicInteger();
    private final AtomicLong droppedLookups = new AtomicLong();
    private volatile long lastDropLogMs = 0;

    /** Until when nobody is asked about, after a question that got no answer. */
    private volatile long pausedUntil;
    private final AtomicInteger unansweredInARow = new AtomicInteger();

    /** The visitors nobody was asked about since the last question: the lane tells the health, never a request. */
    private final AtomicInteger notAsked = new AtomicInteger();

    private ReputationBanPolicy() {
        this.clock = Now::millis;
        this.availabilitySource = () -> SpamserviceConnection.get().client() != null;
        this.clientSource = () -> SpamserviceConnection.get().client();
        this.categoriesSource = () -> Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Security.REPUTATION_BAN_CATEGORIES);
        this.thresholdSource = () -> Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Security.REPUTATION_BAN_THRESHOLD);
        this.positiveWeightSource = () -> Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.REPUTATION_POSITIVE_EVENT_WEIGHT);
        this.lookupOverride = null;
        this.banSink = new BanSink() {
            @Override
            public void ban(@NonNull String ip, @NonNull ReputationScore score, BanLadder.@NonNull Suspect suspect,
                            BanService.@NonNull Reports reports) {
                BanService.INSTANCE.reputationBan(ip, BanScope.WEB, suspect, reports,
                    HohenheimSecurity.reputationCause(score, HohenheimViolations::textOf));
            }

            @Override
            public void banFromSsh(@NonNull String ip, BanService.@NonNull Reports reports) {
                BanService.INSTANCE.reputationBan(ip, BanScope.SSH, BanLadder.Suspect.PROGRAM, reports,
                    HohenheimSecurity.verdictCause(BanScope.SSH_ATTACKER_BANNED, BanScope.SSH_ATTACKER_BANNED));
            }
        };
        this.executor = this::enqueueLookup;
    }

    /**
     * Offer the lookup to the bounded lane.
     *
     * @throws RejectedExecutionException when it is full, so the visitor is asked about at a later request
     */
    private void enqueueLookup(@NonNull Runnable task) {
        if (this.pendingLookups.incrementAndGet() <= LOOKUP_QUEUE_CAPACITY) {
            this.lookups.fireAndForget(() -> runLookup(task));
            return;
        }
        this.pendingLookups.decrementAndGet();
        this.droppedLookups.incrementAndGet();
        long now = this.clock.getAsLong();
        if (now - this.lastDropLogMs >= DROP_LOG_THROTTLE_MS) {
            this.lastDropLogMs = now;
            Blast.log("SECURITY: reputation lookup queue full -",
                this.droppedLookups.getAndSet(0), "lookup(s) dropped (fail-open)");
        }
        throw new RejectedExecutionException("the reputation lookup queue is full");
    }

    private void runLookup(@NonNull Runnable task) {
        this.pendingLookups.decrementAndGet();
        try {
            task.run();
        } catch (RuntimeException e) {
            // evaluate() already guards; a failed lookup is logged, the lane runs the next one.
            Blast.log("SECURITY: reputation lookup task failed -", e.getMessage());
        }
    }

    /**
     * Test constructor: inject clock, settings, the lookup, the ban sink, and
     * an executor (null = the real bounded-queue single-worker path).
     */
    ReputationBanPolicy(@NonNull LongSupplier clock,
                         @NonNull Supplier<Boolean> available,
                         @NonNull Supplier<String> categories, @NonNull Supplier<Integer> threshold,
                        @NonNull Supplier<Integer> positiveWeight,
                        @NonNull ReputationLookup lookup, @NonNull BanSink banSink,
                        @Nullable Consumer<Runnable> executor) {
        this.clock = clock;
        this.availabilitySource = available;
        this.clientSource = () -> null;
        this.categoriesSource = categories;
        this.thresholdSource = threshold;
        this.positiveWeightSource = positiveWeight;
        this.lookupOverride = lookup;
        this.banSink = banSink;
        this.executor = executor != null ? executor : this::enqueueLookup;
    }

    /** Test seam: current size of the per-IP recheck-throttle map. */
    int trackedCount() {
        return this.recentlyChecked.size();
    }

    /**
     * Called on the proxy hot path for every client IP neither banned nor this installation's own, at a request, at a
     * relayed TCP connection and at a failed SSH sign-in alike: cheap throttle checks inline, the actual
     * lookup+decision on a background job.
     */
    public void noteRequest(@Nullable String ip) {
        refreshSettings();
        ReputationScore.Settings snapshot = this.settings;
        if (!this.available || ip == null || !IpLiterals.isLiteral(ip)) {
            return;
        }

        long now = this.clock.getAsLong();
        String actorKey = ProtectedVisitors.keyOf(ip);
        if (actorKey == null) {
            return;
        }
        Asked last = this.recentlyChecked.get(actorKey);
        if (last != null && now < last.again()) {
            return;
        }
        Asked asking = new Asked(now + RECHECK_TTL_MS, last == null ? 0 : last.unanswered());
        if (last == null ? this.recentlyChecked.putIfAbsent(actorKey, asking) != null
                : !this.recentlyChecked.replace(actorKey, last, asking)) {
            return;
        }
        if (this.recentlyChecked.size() > MAX_TRACKED) {
            // AIDEV-NOTE: hard cap, clear() and nothing smarter. A removeIf
            // cutoff scan provably frees NOTHING under an IP-diverse flood
            // (every entry is recent) while burning an O(n) scan on the
            // request thread. Clearing a throttle map is fail-open: worst
            // case some duplicate (client-side cached) lookups.
            this.recentlyChecked.clear();
        }

        if (now < this.pausedUntil) {
            this.notAsked(actorKey, asking);
            return;
        }
        try {
            this.executor.accept(() -> evaluate(ip, actorKey, asking, snapshot));
        } catch (RejectedExecutionException full) {
            this.notAsked(actorKey, asking);
        }
    }

    /** Lets a visitor nobody asked about be asked about soon, and counts him as one without an answer. */
    private void notAsked(@NonNull String actorKey, @NonNull Asked asking) {
        this.notAsked.incrementAndGet();
        this.recentlyChecked.replace(actorKey, asking, new Asked(Math.max(this.pausedUntil,
            this.clock.getAsLong() + ASK_AGAIN.delayAfter(1).toMillis()), asking.unanswered()));
    }

    /** No answer came: the visitor is asked about again soon, and nobody at all for a moment. */
    private void unanswered(@NonNull String actorKey, @NonNull Asked asking, @Nullable String detail,
                            @Nullable Duration named) {
        long now = this.clock.getAsLong();
        this.pausedUntil = now + ASK_AGAIN.delayAfter(this.unansweredInARow.incrementAndGet(), named).toMillis();
        int times = asking.unanswered() + 1;
        this.recentlyChecked.replace(actorKey, asking, new Asked(Math.max(this.pausedUntil,
            now + ASK_AGAIN.delayAfter(times).toMillis()), times));
        SpamserviceHealth.active().recordFailure(HEALTH_CAPABILITY, detail);
    }

    private void answered() {
        this.unansweredInARow.set(0);
        this.pausedUntil = 0;
        SpamserviceHealth.active().recordSuccess(HEALTH_CAPABILITY);
    }

    /** {@link #noteRequest} for a visitor nobody asked {@link ProtectedVisitors} about yet: one of ours is not noted. */
    public void noteVisitor(@Nullable String ip) {
        if (!ProtectedVisitors.protects(ip)) {
            noteRequest(ip);
        }
    }

    /** The async part: pull reputation, keep its facts, and ban when the category sum crosses the threshold. */
    private void evaluate(@NonNull String ip, @NonNull String actorKey, @NonNull Asked asking,
                          ReputationScore.@NonNull Settings settings) {
        try {
            SpamserviceHealth.active().recordNotAsked(HEALTH_CAPABILITY, this.notAsked.getAndSet(0));
            if (this.clock.getAsLong() < this.pausedUntil) {
                // Queued before the service stopped answering.
                this.notAsked(actorKey, asking);
                return;
            }
            ReputationLookup lookup = resolveLookup();
            if (lookup == null) {
                return;
            }
            Reputation reputation;
            try {
                reputation = lookup.lookup(ip);
            } catch (SpamserviceApiException refused) {
                if (refused.status() == 400) {
                    // An answer: it knows nothing of what it cannot read as an address.
                    this.answered();
                } else {
                    this.unanswered(actorKey, asking, refused.getMessage(), refused.retryAfter());
                }
                return;
            }
            if (reputation == null) {
                // Fail-open: no data (down, refused) is never a ban
                // signal -- but sustained failure must not stay silent.
                this.unanswered(actorKey, asking, null, null);
                return;
            }
            this.answered();
            this.recentlyChecked.replace(actorKey, asking, new Asked(asking.again(), 0));
            VisitorFacts.INSTANCE.learn(ip, reputation);
            if (!settings.enabled()) {
                return;
            }

            BanService.Reports reports = reportsOf(reputation, settings);
            if (ReputationScore.bannedOverSsh(reputation)) {
                this.banSink.banFromSsh(ip, reports);
            }
            ReputationScore score = ReputationScore.calculate(reputation, settings);
            if (!score.reaches(settings)) {
                return;
            }
            this.banSink.ban(ip, score, score.suspect(settings), reports);
        } catch (RuntimeException e) {
            // The lookup contract is fail-open; anything else must not kill the job runner.
            Blast.log("SECURITY: reputation evaluation failed for", ip, "-", e.getMessage());
        }
    }

    /** @return over how long reports count, and when the newest in a category that bans here was seen */
    private static BanService.@NonNull Reports reportsOf(@NonNull Reputation reputation,
                                                         ReputationScore.@NonNull Settings settings) {
        long newest = reputation.events().entrySet().stream().filter(events -> events.getValue() != null
                && (settings.categories().contains(events.getKey())
                    || events.getValue().types().containsKey(BanScope.SSH_ATTACKER_BANNED)))
            .mapToLong(events -> events.getValue().lastAt()).max().orElse(0);
        return new BanService.Reports(Duration.ofDays(reputation.windowDays()),
            newest > 0 ? Instant.ofEpochMilli(newest) : null);
    }

    /**
     * Asks anew, past every cache, whether what is reported of an address still earns a ban in a scope.
     *
     * @param extraDays how many days older than usual a report may be and count, for a ban made that long ago
     * @return null when the service does not answer or no reputation bans anybody here
     */
    @Nullable Boolean stillEarnsBan(@NonNull SpamserviceClient client, @NonNull String ip, int extraDays,
                                  @NonNull BanScope scope) {
        refreshSettings();
        ReputationScore.Settings snapshot = this.settings;
        Reputation reputation = snapshot.enabled() ? client.reputationNow(ip, extraDays) : null;
        return reputation == null ? null : switch (scope) {
            case WEB -> ReputationScore.calculate(reputation, snapshot).reaches(snapshot);
            case SSH -> ReputationScore.bannedOverSsh(reputation);
            case EVERYTHING -> ReputationScore.bannedOverSsh(reputation) || earnsEverything(reputation, snapshot);
        };
    }

    /** @return whether what only a program does earns the ban by itself: a server's verdict on the sites is such */
    private static boolean earnsEverything(@NonNull Reputation reputation, ReputationScore.@NonNull Settings settings) {
        ReputationScore score = ReputationScore.calculate(reputation, settings);
        return score.reaches(settings) && score.suspect(settings) == BanLadder.Suspect.PROGRAM;
    }

    /** @return what bans over other servers' reports go by now; no categories where nobody is banned over them */
    ReputationScore.@NonNull Settings settings() {
        refreshSettings();
        return this.settings;
    }

    private @Nullable ReputationLookup resolveLookup() {
        if (this.lookupOverride != null) {
            return this.lookupOverride;
        }
        SpamserviceClient current = this.clientSource.get();
        return current != null ? current::requireReputation : null;
    }

    private void refreshSettings() {
        long now = this.clock.getAsLong();
        if (now - this.settingsReadAt < SETTINGS_TTL_MS) {
            return;
        }
        this.settingsReadAt = now;

        this.available = Boolean.TRUE.equals(this.availabilitySource.get());
        this.settings = ReputationScore.Settings.of(this.categoriesSource.get(),
            this.thresholdSource.get(), this.positiveWeightSource.get(), this.available);
    }

    static @NonNull Set<String> parseCategories(@Nullable String setting) {
        return ReputationScore.parseCategories(setting);
    }

    /** Test seam: forget throttle state and force a settings re-read. */
    void resetForTests() {
        this.recentlyChecked.clear();
        this.pausedUntil = 0;
        this.unansweredInARow.set(0);
        this.notAsked.set(0);
        this.settingsReadAt = 0;
    }
}
