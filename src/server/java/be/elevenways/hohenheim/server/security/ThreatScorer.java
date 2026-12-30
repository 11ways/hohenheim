package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.proxy.VisitorLimit;
import be.elevenways.hohenheim.server.proxy.auth.ProxyAuthThrottle;
import be.elevenways.hohenheim.server.source.BuildHookHandler;
import be.elevenways.hohenheim.server.source.GitWebhookHandler;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.SecurityEventTypes;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Per-source-IP threat scoring (the generalized successor of the proxy's
 * IpReputationTracker): WEIGHTED security events are counted in a sliding
 * window and decayed by the good answers the served sites give, so a
 * hostname-scanning bot gets banned while a user with one stale bookmark
 * recovers. Crossing the threshold triggers the installed auto-ban callback
 * (BanService).
 * Enforcement NEVER reads the scorer directly: ban rows are the only
 * enforcement truth, so every refused IP has an auditable, liftable row;
 * {@link #isOverThreshold} remains as a query for tests and metrics only.
 *
 * Only IPs that have scored are tracked; the per-IP ring buffer caps how many
 * events can count (2x the ban threshold, min 64).
 *
 * @author  Jelle De Loecker
 * @since   0.3.0
 */
public final class ThreatScorer {

    /**
     * How many actors are remembered at once: about twenty times what a busy server scores in a day, at some 1.5 KB
     * each.
     */
    static final int MAX_ENTRIES = 20_000;

    /** What a full table is brought back to: the least recently scored tenth goes. */
    private static final int KEPT_ENTRIES = MAX_ENTRIES / 10 * 9;

    /** The shortest time between two evictions: each walks the whole table, on a request's thread. */
    private static final long EVICT_EVERY_MS = 1_000;
    private static final long SETTINGS_TTL_MS = 10_000;

    /** Distinct missed names remembered per actor: past the ban threshold's default, so a ban's evidence fits. */
    private static final int MISSED_NAMES_KEPT = 64;

    /** The longest a hostname is remembered as asked for: a Host header is the client's, its length is not. */
    private static final int MISSED_NAME_MAX_LENGTH = 253;

    /**
     * One actor's requests for names this server does not serve.
     *
     * @param actor  the actor key (the address for v4, its /64 for v6)
     * @param names  the distinct names it asked for, the most recent first, at most {@link #MISSED_NAMES_KEPT}
     * @param lastMs when it last asked for one
     */
    public record Misses(@NonNull String actor, @NonNull List<String> names, long lastMs) {
    }

    /** So the third probe bans, here and from the shared reputation: nobody asks for a password file by accident. */
    public static final int PROBE_WEIGHT = 9;

    /** The weight of an event that bans by itself. */
    private static final int ENOUGH = Integer.MAX_VALUE;

    /**
     * What one event of a type is worth, and who may have caused it.
     *
     * @param weight what it adds to an address's score here
     * @param doer   who may be behind it
     */
    private record Weighing(int weight, @NonNull Doer doer) {
    }

    /** Who may be behind an event; how long a ban over it lasts follows from it ({@link BanLadder}). */
    private enum Doer {

        /** Nobody does this by hand. */
        PROGRAM,

        /** A sign-in that failed: a person types one, and never one after the other within {@link #TYPED_APART_MS}. */
        TYPED,

        /** A person, or a program one runs, may do this; so may whatever nobody judged. */
        PERHAPS_A_PERSON
    }

    /** What a person needs at least between two sign-ins that failed, on average: reading the refusal and typing. */
    private static final long TYPED_APART_MS = 3_000;

    /** How many failed sign-ins make an average that says something: a form sent twice by one click makes none. */
    private static final int TYPED_ENOUGH = 5;

    // AIDEV-NOTE: hardcoded per-type weights on purpose -- they become settings
    // when someone actually needs to tune them, not before. Unknown types use
    // the security.default_event_weight setting.
    //
    // AIDEV-NOTE: keyed by the SecurityEventTypes CONSTANTS, never by re-spelled
    // literals. The literals were a silent second copy of zenit's vocabulary: a rename
    // there compiled fine here and quietly demoted the renamed event to the default
    // weight, which is a scoring change nobody would see. {@link #isClassified} plus
    // ThreatScorerTest's coverage journey close the other half -- a NEW zenit event type
    // now fails the build until somebody decides what it is worth.
    //
    // AIDEV-NOTE: the ssh.* family is weighted so an ordinary human fumble stays far
    // from the default threshold of 25 while a sweep crosses it in seconds. A wrong KEY
    // is the cheapest signal on purpose (an agent offering three stale keys is routine
    // and must never ban the owner); an invalid USERNAME and a protocol abuse are what
    // only a scanner does, and "maximum authentication attempts exceeded" already means
    // sshd counted several failures itself.
    //
    // AIDEV-NOTE: http.permission_denied is an AUTHENTICATED principal refused a route its
    // grants do not cover. That is routine for a real person (a stale tab after a role
    // change, a shared admin link opened by a tenant) and the actor is already accountable
    // by identity, so it carries the lowest weight there is: only a session sweeping
    // forbidden routes with no ordinary traffic in between ever reaches the threshold.
    // Explicit rather than DEFAULT_WEIGHTED so an operator raising the default for unknown
    // types never makes a colleague behind the same NAT bannable by it.
    //
    // AIDEV-NOTE: who may be behind a type stands beside its weight, so a new type is judged for both at once. An SSH
    // password or key that failed is never judged by its speed: a file program with a wrong saved password tries again
    // by itself, and a person's agent offers every key it holds within one second.
    private static final Map<String, Weighing> EVENT_WEIGHTS = Map.ofEntries(
        Map.entry(SecurityEventTypes.AUTH_LOGIN_FAILED, new Weighing(3, Doer.TYPED)),
        Map.entry(SecurityEventTypes.AUTH_LOCKOUT, new Weighing(10, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.RATE_LIMITED, new Weighing(1, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.CSRF_FAILURE, new Weighing(2, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.PERMISSION_DENIED, new Weighing(1, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.DOMAIN_MISS, new Weighing(1, Doer.PROGRAM)),
        Map.entry(SecurityEventTypes.PROBE, new Weighing(PROBE_WEIGHT, Doer.PROGRAM)),
        Map.entry(SiteProbes.SECRET_FILE, new Weighing(PROBE_WEIGHT, Doer.PROGRAM)),
        Map.entry(SiteProbes.SUSPECT, new Weighing(PROBE_WEIGHT, Doer.PROGRAM)),
        // One is enough, whatever the threshold is set to (weightOf).
        Map.entry(SiteProbes.ATTACK, new Weighing(ENOUGH, Doer.PROGRAM)),
        Map.entry(SecurityEventTypes.SITE_LOGIN_FAILED, new Weighing(3, Doer.TYPED)),
        // Twice a wrong password: whoever has an account there knows its name.
        Map.entry(SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT, new Weighing(6, Doer.TYPED)),
        // The outcome is unknown, so only bulk bans: the thirteenth inside the window, past what a phone app sends.
        Map.entry(SecurityEventTypes.SITE_LOGIN_ATTEMPT, new Weighing(2, Doer.PROGRAM)),
        // This server's own verdict, already a ban here: worth nothing more here, everything to the others.
        Map.entry(SecurityEventTypes.ATTACKER_BANNED, new Weighing(0, Doer.PROGRAM)),
        Map.entry(BanScope.SSH_ATTACKER_BANNED, new Weighing(0, Doer.PROGRAM)),
        // Counted by a rule of their own (LoginTries); what sshd and SFTP said of them was scored as it came.
        Map.entry(BanScope.SSH_SERVER_LOGIN_FAILED, new Weighing(0, Doer.PERHAPS_A_PERSON)),
        Map.entry(BanScope.SSH_UNKNOWN_NAME, new Weighing(0, Doer.PERHAPS_A_PERSON)),
        Map.entry(BanScope.SSH_PASSWORD_TRIED, new Weighing(0, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.SSH_INVALID_USER, new Weighing(4, Doer.PROGRAM)),
        Map.entry(SecurityEventTypes.SSH_PASSWORD_FAILED, new Weighing(3, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.SSH_PUBLICKEY_FAILED, new Weighing(1, Doer.PERHAPS_A_PERSON)),
        Map.entry(SecurityEventTypes.SSH_PREAUTH_ABORT, new Weighing(2, Doer.PROGRAM)),
        Map.entry(SecurityEventTypes.SSH_MAX_ATTEMPTS, new Weighing(6, Doer.PROGRAM)),
        Map.entry(SecurityEventTypes.SSH_PROTOCOL_ABUSE, new Weighing(4, Doer.PROGRAM)));
    private static final int WS_EVENT_WEIGHT = 2;

    /**
     * The signals of served sites, which no page load forgives: they only leave with the window.
     *
     * AIDEV-NOTE: a guesser that loads one good page per guess earned back what each guess cost and was never banned.
     * A week of six servers' requests held no visitor these would ban (ruling 8, 2026-12-22).
     */
    private static final Set<String> STANDING = Set.of(SecurityEventTypes.PROBE,
        SiteProbes.SECRET_FILE, SiteProbes.SUSPECT, SiteProbes.ATTACK, SecurityEventTypes.SITE_LOGIN_FAILED,
        SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT, SecurityEventTypes.SITE_LOGIN_ATTEMPT);

    /** The sign-ins a site refused, which one it accepts of the same visitor forgives. */
    private static final Set<String> REFUSED_AT_A_SITE = Set.of(SecurityEventTypes.SITE_LOGIN_FAILED,
        SecurityEventTypes.SITE_LOGIN_UNKNOWN_ACCOUNT);

    /** The event detail naming the site (its hostname) a visitor's sign-in was seen at. */
    public static final String SITE_DETAIL = "domain";

    // AIDEV-NOTE: a RATE_LIMITED refusal is worth what the REFUSING POLICY says it is, read
    // off the event's policy detail and keyed by the policies' own bucket names, never a
    // re-spelled literal. A forge redelivering webhooks is a legitimate peer shouting, not an
    // attack (scoring it banned GitHub's hook range), and so is a CI loop over a build hook it
    // holds the URL of (that budget is spent only once the token named a live hook), while a
    // proxy-auth refusal IS credential guessing. A visitor past an address's limit asked a lot
    // at once, which is no hostility: bans come from what he asks for. A policy missing here
    // keeps the type's weight: fail closed toward banning (a burst of unknown build hook tokens
    // does). A refusal spent from the shared overflow bucket scores nothing whatever the policy,
    // because an address sharing that bucket is one of many strangers, not the abuser.
    private static final Map<String, Integer> RATE_LIMITED_POLICY_WEIGHTS = Map.of(
        Objects.requireNonNull(GitWebhookHandler.POLICY.bucketName(), "webhook policy name"), 0,
        Objects.requireNonNull(BuildHookHandler.HOOK_POLICY.bucketName(), "build hook policy name"), 0,
        VisitorLimit.POLICY, 0,
        Objects.requireNonNull(ProxyAuthThrottle.POLICY.bucketName(), "proxy-auth policy name"),
        EVENT_WEIGHTS.get(SecurityEventTypes.RATE_LIMITED).weight());

    /** Every {@code ws.*} handshake refusal shares {@link #WS_EVENT_WEIGHT}. */
    private static final String WS_PREFIX = "ws.";

    /**
     * Event types DELIBERATELY left at {@code security.default_event_weight}, each with
     * the reason -- the declaration slot that keeps "we decided this is worth 1" distinct
     * from "nobody has looked at it yet". Empty today: every known type is either weighted
     * above, covered by the {@code ws.} rule, or classified positive.
     */
    private static final Map<String, String> DEFAULT_WEIGHTED = Map.of();

    /**
     * An actor over the ban threshold.
     *
     * @param ip      the ACTOR KEY: the exact address for v4, the {@code <network>/64} for v6 (rotating addresses inside
     *                one /64 share a score)
     * @param type    the event type that tipped it
     * @param score   its points inside the window
     * @param events  how many events of {@code type} this actor set off inside the window, the ban's evidence in words
     *                ("tried 26 names"); a successful hit forgives score, never events
     * @param suspect who may be behind what it did inside the window
     * @param fast    whether its failed sign-ins came faster than a person types
     */
    public record Crossing(@NonNull String ip, @NonNull String type, int score, int events,
                           BanLadder.@NonNull Suspect suspect, boolean fast) {
    }

    /** Callback fired when an actor's weighted score crosses the ban threshold. */
    public interface AutoBanTrigger {
        void onThresholdCrossed(@NonNull Crossing crossing);
    }

    private final LongSupplier clock;
    private final IntSupplier windowSecondsSource;
    private final IntSupplier banThresholdSource;
    private final IntSupplier decayPerHitSource;
    private final IntSupplier defaultWeightSource;

    private volatile @Nullable AutoBanTrigger autoBanTrigger;

    // Settings snapshot, refreshed at most every SETTINGS_TTL_MS (read on the hot path).
    // AIDEV-NOTE: initial readAt must be 0, not Long.MIN_VALUE -- "now - MIN_VALUE" overflows
    // negative, the staleness check never fires, and settings changes are silently ignored.
    private volatile long settingsReadAt = 0;
    private volatile int windowSeconds = 300;
    private volatile int banThreshold = 25;
    private volatile int decayPerHit = 2;
    private volatile int defaultWeight = 1;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    /** When the table was last brought back under its cap; 0 before the first time. */
    private final AtomicLong evictedAt = new AtomicLong();

    /** A ring of the events an actor scored, one slot each (at 0 means empty), with the points each still counts. */
    private static final class Entry {
        final long[] at;
        final String[] types;
        /** The site a sign-in failed at, null for every other event. */
        final String[] sites;
        final int[] points;
        volatile long lastTouchMs;
        /** The names this actor asked for that nothing serves, with when it last did, least recent first. */
        final LinkedHashMap<String, Long> missedNames = new LinkedHashMap<>(16, 0.75f, true);

        Entry(int capacity) {
            this.at = new long[capacity];
            this.types = new String[capacity];
            this.sites = new String[capacity];
            this.points = new int[capacity];
        }

        synchronized void addEvents(long now, long windowStart, String type, @Nullable String site, int weight,
                                    int events) {
            for (int i = 0; i < events; i++) {
                int slot = this.slotToReuse(windowStart);
                this.at[slot] = now;
                this.types[slot] = type;
                this.sites[slot] = site;
                this.points[slot] = weight;
            }
            this.lastTouchMs = now;
        }

        /** A slot out of the window, else a forgiven one, else the oldest: a forgiven event pushes out no other. */
        private int slotToReuse(long windowStart) {
            int chosen = 0;
            for (int i = 0; i < this.at.length; i++) {
                if (this.at[i] <= windowStart) {
                    return i;
                }
                boolean forgiven = this.points[i] == 0;
                boolean chosenForgiven = this.points[chosen] == 0;
                if (forgiven != chosenForgiven ? forgiven : this.at[i] < this.at[chosen]) {
                    chosen = i;
                }
            }
            return chosen;
        }

        /**
         * What the events inside the window say of who set them off: a program when more than half of the score is of
         * what only a program does, or when the failed sign-ins came faster than a person types.
         *
         * AIDEV-NOTE: more than half, not past the threshold alone: whoever guesses SSH names sets off a wrong password
         * with every unknown name, so what only a program does shares its score with what a person could have done. One
         * mistyped name before the wrong passwords of the right one stays far under half.
         */
        synchronized Crossing crossing(String actor, String type, int score, long windowStart) {
            int events = 0;
            int programs = 0;
            int typed = 0;
            long firstTyped = Long.MAX_VALUE;
            long lastTyped = 0;
            for (int i = 0; i < this.at.length; i++) {
                if (this.at[i] <= windowStart) {
                    continue;
                }
                events += type.equals(this.types[i]) ? 1 : 0;
                switch (doerOf(this.types[i])) {
                    case PROGRAM -> programs += this.points[i];
                    case TYPED -> {
                        if (this.points[i] > 0) {   // a sign-in the site accepted since forgave the others
                            typed++;
                            firstTyped = Math.min(firstTyped, this.at[i]);
                            lastTyped = Math.max(lastTyped, this.at[i]);
                        }
                    }
                    case PERHAPS_A_PERSON -> {
                    }
                }
            }
            boolean fast = typed >= TYPED_ENOUGH && lastTyped - firstTyped < TYPED_APART_MS * (typed - 1);
            return new Crossing(actor, type, score, events, fast || programs * 2 > score
                ? BanLadder.Suspect.PROGRAM : BanLadder.Suspect.PERHAPS_A_PERSON, fast);
        }

        synchronized void addMiss(long now, String name) {
            missedNames.put(name, now);
            if (missedNames.size() > MISSED_NAMES_KEPT) {
                missedNames.remove(missedNames.keySet().iterator().next());
            }
        }

        /** The names missed since {@code since}, the most recent first; null when none was. */
        synchronized @Nullable Misses missesSince(String actor, long since) {
            List<String> names = new ArrayList<>();
            long last = 0;
            for (Map.Entry<String, Long> missed : missedNames.entrySet()) {
                if (missed.getValue() >= since) {
                    names.addFirst(missed.getKey());
                    last = Math.max(last, missed.getValue());
                }
            }
            return names.isEmpty() ? null : new Misses(actor, List.copyOf(names), last);
        }

        synchronized int recentPointCount(long windowStart) {
            int count = 0;
            for (int i = 0; i < this.at.length; i++) {
                if (this.at[i] > windowStart) {
                    count += this.points[i];
                }
            }
            return count;
        }

        /** Forgives the n oldest points a good answer may forgive. */
        synchronized void decay(int n) {
            int left = n;
            while (left > 0) {
                int oldest = -1;
                for (int i = 0; i < this.at.length; i++) {
                    if (this.points[i] > 0 && !STANDING.contains(this.types[i])
                            && (oldest == -1 || this.at[i] < this.at[oldest])) {
                        oldest = i;
                    }
                }
                if (oldest == -1) {
                    return;
                }
                int forgiven = Math.min(left, this.points[oldest]);
                this.points[oldest] -= forgiven;
                left -= forgiven;
            }
        }

        synchronized void forgiveSignIns(String site) {
            for (int i = 0; i < this.at.length; i++) {
                if (site.equals(this.sites[i]) && REFUSED_AT_A_SITE.contains(this.types[i])) {
                    this.points[i] = 0;
                }
            }
        }
    }

    public ThreatScorer() {
        this(Now::millis,
            () -> Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DOMAIN_MISS_WINDOW_SECONDS),
            () -> Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DOMAIN_MISS_BAN_THRESHOLD),
            () -> Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DOMAIN_MISS_DECAY_PER_HIT),
            () -> Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.DEFAULT_EVENT_WEIGHT));
    }

    /** Test constructor: inject the clock and the windowing knobs. */
    ThreatScorer(LongSupplier clock, IntSupplier windowSeconds,
                 IntSupplier banThreshold, IntSupplier decayPerHit,
                 IntSupplier defaultWeight) {
        this.clock = clock;
        this.windowSecondsSource = windowSeconds;
        this.banThresholdSource = banThreshold;
        this.decayPerHitSource = decayPerHit;
        this.defaultWeightSource = defaultWeight;
    }

    /** Install the callback fired when an IP crosses the ban threshold (null clears). */
    public void setAutoBanTrigger(@Nullable AutoBanTrigger trigger) {
        this.autoBanTrigger = trigger;
    }

    /**
     * Whether somebody has actually DECIDED what this event type is worth, as opposed to
     * it falling through to the default weight because nobody noticed it exists.
     *
     * @return true when the type carries an explicit weight, rides the {@code ws.} rule,
     *         is declared default-weighted, or is classified positive (never scored)
     */
    public static boolean isClassified(@Nullable String type) {
        return type != null
            && (EVENT_WEIGHTS.containsKey(type)
                || type.startsWith(WS_PREFIX)
                || DEFAULT_WEIGHTED.containsKey(type)
                || SecurityEventClassification.isPositive(type));
    }

    /** The ban-score weight of one occurrence of this event type. */
    public int weightOf(String type) {
        Weighing weighing = type == null ? null : EVENT_WEIGHTS.get(type);
        if (weighing != null) {
            if (weighing.weight() == ENOUGH) {
                refreshSettings();
                return Math.max(1, banThreshold + 1);
            }
            return weighing.weight();
        }
        if (type != null && type.startsWith(WS_PREFIX)) {
            return WS_EVENT_WEIGHT;
        }
        refreshSettings();
        return Math.max(1, defaultWeight);
    }

    private static @NonNull Doer doerOf(@NonNull String type) {
        Weighing weighing = EVENT_WEIGHTS.get(type);
        return weighing == null ? Doer.PERHAPS_A_PERSON : weighing.doer();
    }

    /** @return whether only a program sets off events of this type, whoever reported them */
    static boolean onlyAProgram(@NonNull String type) {
        return doerOf(type) == Doer.PROGRAM;
    }

    /**
     * What one event of a type weighs in the score of a shared reputation: one, except what one server is surer of. A
     * probe weighs what it does on the server that saw it, since a server bans at the third and reports no more of that
     * address; a server's own verdict reaches the threshold alone, whatever it is.
     */
    static int reportedWeightOf(@NonNull String type, int threshold) {
        return switch (type) {
            case SecurityEventTypes.PROBE, SiteProbes.SECRET_FILE -> PROBE_WEIGHT;
            case SecurityEventTypes.ATTACKER_BANNED -> Math.max(1, threshold);
            default -> 1;
        };
    }

    private void refreshSettings() {
        long now = clock.getAsLong();
        if (now - settingsReadAt < SETTINGS_TTL_MS) {
            return;
        }
        settingsReadAt = now;
        windowSeconds = windowSecondsSource.getAsInt();
        banThreshold = banThresholdSource.getAsInt();
        decayPerHit = decayPerHitSource.getAsInt();
        defaultWeight = defaultWeightSource.getAsInt();
    }

    /** The scoring key of a source address ({@link ProtectedVisitors#keyOf}); what is no address stays as given. */
    private static String keyFor(String ip) {
        if (ip != null && ip.indexOf(':') >= 0) {
            String key = ProtectedVisitors.keyOf(ip);
            if (key != null) {
                return key;
            }
        }
        return ip;
    }

    /** Record a good answer to an ordinary request: forgive this actor's oldest points, never a standing one. */
    public void recordHit(String ip) {
        Entry entry = entries.get(keyFor(ip));
        if (entry == null) {
            return;
        }
        refreshSettings();
        entry.decay(decayPerHit);
    }

    /** Record a sign-in the site accepted: this actor's own failed ones at that site no longer count. */
    public void recordSignIn(@NonNull String ip, @NonNull String site) {
        Entry entry = entries.get(keyFor(ip));
        if (entry != null) {
            entry.forgiveSignIns(site);
        }
    }

    /**
     * Record weighted occurrences of a local (in-process) event for this IP
     * and return its current in-window score. Fires the auto-ban trigger when
     * the score crosses the threshold (the trigger dedupes already-banned IPs
     * itself).
     */
    public int recordEvent(String ip, String type, int count) {
        int events = Math.max(1, count);
        return record(ip, type, null, Math.max(1, weightOf(type)), events);
    }

    /**
     * The ban-score weight of one reported event: its type's, except a {@link
     * SecurityEventTypes#RATE_LIMITED} refusal, which weighs what its refusing policy is worth.
     *
     * @return 0 for an event that must never count toward a ban
     */
    public int weightOf(@NonNull String type, @Nullable Map<String, String> detail) {
        if (!SecurityEventTypes.RATE_LIMITED.equals(type) || detail == null) {
            return weightOf(type);
        }
        if ("true".equals(detail.get(SecurityEventTypes.RATE_LIMITED_SHARED_BUDGET))) {
            return 0;
        }
        String policy = detail.get(SecurityEventTypes.RATE_LIMITED_POLICY);
        Integer weight = policy == null ? null : RATE_LIMITED_POLICY_WEIGHTS.get(policy);
        return weight != null ? weight : weightOf(type);
    }

    /**
     * Record one reported event for this IP at {@link #weightOf(String, Map)}; an event
     * weighing 0 records nothing and fires no ban.
     */
    public void recordEvent(@NonNull String ip, @NonNull String type,
                            @Nullable Map<String, String> detail) {
        int weight = weightOf(type, detail);
        if (weight > 0) {
            record(ip, type, detail == null ? null : detail.get(SITE_DETAIL), weight, 1);
        }
    }

    private int record(String ip, String type, @Nullable String site, int weight, int events) {
        refreshSettings();
        long now = clock.getAsLong();

        String key = keyFor(ip);
        Entry entry = entries.computeIfAbsent(key,
            k -> new Entry(Math.max(64, banThreshold * 2)));
        long windowStart = now - windowSeconds * 1000L;
        entry.addEvents(now, windowStart, type, REFUSED_AT_A_SITE.contains(type) ? site : null,
            weight, Math.min(events, entry.at.length));

        if (entries.size() > MAX_ENTRIES) {
            evict(now);
        }

        int score = entry.recentPointCount(windowStart);
        AutoBanTrigger trigger = this.autoBanTrigger;
        if (trigger != null && score > banThreshold) {
            trigger.onThresholdCrossed(entry.crossing(key, type, score, windowStart));
        }
        return score;
    }

    /**
     * Drops the least recently scored actors of a full table, at most once a second: a flood of new addresses pushes
     * out the ones that went quiet, never the actor scoring now, and costs one walk a second however fast it comes.
     */
    private void evict(long now) {
        long last = evictedAt.get();
        if ((last != 0 && now - last < EVICT_EVERY_MS) || !evictedAt.compareAndSet(last, now)) {
            return;
        }
        // The touches are read once: an entry touched while the list is sorted would break its order.
        record Touched(String actor, Entry entry, long at) {
        }
        List<Touched> actors = new ArrayList<>(entries.size());
        entries.forEach((actor, entry) -> actors.add(new Touched(actor, entry, entry.lastTouchMs)));
        actors.sort(Comparator.comparingLong(Touched::at));
        for (Touched oldest : actors.subList(0, Math.max(0, actors.size() - KEPT_ENTRIES))) {
            entries.remove(oldest.actor(), oldest.entry());
        }
    }

    /**
     * Record a request for a hostname no route answers: a {@link SecurityEventTypes#DOMAIN_MISS} event, and the name
     * kept for {@link #recentMisses}.
     *
     * @return the actor's in-window score, as {@link #recordEvent(String, String, int)}
     */
    public int recordMiss(String ip, @Nullable String hostname) {
        int score = recordEvent(ip, SecurityEventTypes.DOMAIN_MISS, 1);
        Entry entry = entries.get(keyFor(ip));
        if (entry != null && hostname != null && !hostname.isBlank()) {
            String name = hostname.trim().toLowerCase(Locale.ROOT);
            entry.addMiss(clock.getAsLong(),
                name.length() > MISSED_NAME_MAX_LENGTH ? name.substring(0, MISSED_NAME_MAX_LENGTH) : name);
        }
        return score;
    }

    /** @return whether an actor's request for this very name was counted inside the window */
    public boolean missedLately(@NonNull String ip, @NonNull String hostname) {
        refreshSettings();
        Entry entry = entries.get(keyFor(ip));
        Misses missed = entry == null ? null : entry.missesSince(ip, clock.getAsLong() - windowSeconds * 1000L);
        return missed != null && missed.names().contains(hostname.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * The actors that asked for names this server does not serve since {@code sinceMs}, the most recent first.
     *
     * AIDEV-NOTE: the scorer's own state, nothing stored: a restart forgets it, as it forgets the scores that ban,
     * and a full table forgets the actors that scored longest ago ({@link #MAX_ENTRIES}).
     */
    public @NonNull List<Misses> recentMisses(long sinceMs, int limit) {
        List<Misses> misses = new ArrayList<>();
        for (Map.Entry<String, Entry> actor : entries.entrySet()) {
            Misses missed = actor.getValue().missesSince(actor.getKey(), sinceMs);
            if (missed != null) {
                misses.add(missed);
            }
        }
        misses.sort(Comparator.comparingLong(Misses::lastMs).reversed());
        return misses.size() > limit ? List.copyOf(misses.subList(0, limit)) : List.copyOf(misses);
    }

    /** @return the window the scorer counts in, in seconds */
    public int windowSeconds() {
        refreshSettings();
        return windowSeconds;
    }

    /** @return the score past which an actor is blocked */
    public int banThreshold() {
        refreshSettings();
        return banThreshold;
    }

    /** Whether this source actor's in-window weighted score exceeds the ban threshold. */
    public boolean isOverThreshold(String ip) {
        return scoreOf(ip) > banThreshold;
    }

    /** @return this source actor's in-window weighted score, 0 for one never scored */
    public int scoreOf(String ip) {
        refreshSettings();
        Entry entry = entries.get(keyFor(ip));
        if (entry == null) {
            return 0;
        }
        return entry.recentPointCount(clock.getAsLong() - windowSeconds * 1000L);
    }
}
