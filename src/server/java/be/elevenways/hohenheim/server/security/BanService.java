package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.eval.Truth;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.DatasourceDerived;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * IP ban lifecycle: creation (auto from the threat scorer and the reputation
 * policy, manual from the admin), lifting, expiry, the O(1) in-memory
 * active-ban cache the proxy hot paths consult, the nftables enforcement
 * tier, and the global auto-ban budget every automatic path shares. The bans
 * table is the source of truth; the cache refreshes on every mutation and at
 * boot.
 *
 * Ban granularity: v4 actors are banned by exact address, v6 actors by their
 * /64 network (a single v6 actor controls the whole /64) -- every entry point
 * normalizes v6 targets to the {@code <network>/64} key stored in the ip
 * column, and lookups normalize the incoming address the same way (O(1), no
 * CIDR scans).
 *
 * AIDEV-NOTE: the proxy calls in from Undertow I/O threads (the ban check on every request,
 * the threat scorer's threshold trigger), so those two entry points never touch the database,
 * nftables or this object's monitor. {@link #isBanned} is a read of the volatile snapshot, and
 * {@link #autoBan} only screens the target in memory and hands the write to ONE background ban
 * writer; the writer does the lookup, the row, the {@code sudo nft} call and the budget under
 * the monitor, where only it and the admin-driven mutations meet.
 */
public final class BanService {

    public static final BanService INSTANCE = new BanService(new NftService());

    /** The event type a ban over a shared reputation is stored with. */
    static final String REPUTATION = "reputation";

    /** How long a person's lift holds automatic bans of the address off, however long the lifted ban was. */
    private static final Duration LIFT_HOLDS = Duration.ofHours(24);

    private static final long AUTO_BAN_WINDOW_MS = 3_600_000;

    /** How many distinct automatic bans may wait for the writer before new ones are dropped. */
    static final int WRITER_QUEUE_CAPACITY = 1024;

    private final NftService nft;
    private final LongSupplier clock;
    private final SecurityNotifier notifier;
    private final Executor writer;

    /** Where a person's lift goes once no ban of the address is left: to the servers sharing the reputation. */
    interface LiftSink {
        void lifted(int banId, @NonNull String address, @NonNull Instant at);
    }

    private final LiftSink lifts;

    /** Whether another server the spam service trusts saw somebody sign in from an address; asked on the ban writer. */
    private final Predicate<String> signedInElsewhere;

    // Keys (target + scope) an automatic ban is queued for, so a flood of threshold crossings
    // from one actor is one write, not one per request.
    private final Set<String> queuedAutoBans = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private final AtomicLong droppedAutoBans = new AtomicLong();
    private volatile long lastDropLogMs;
    private final AtomicBoolean nftBootStarted = new AtomicBoolean();
    private volatile @Nullable CompletableFuture<Void> nftBoot;

    /**
     * When each address banned at the proxy is free again ({@link #FOR_GOOD} for never), bound to its datasource by
     * {@link DatasourceDerived}.
     *
     * AIDEV-NOTE: a ban or a lift rereads its own address alone ({@link #recache}); the whole table is read at boot
     * and after a failure only, since it grows to tens of thousands of rows. The end is kept, so a ban of an hour ends
     * after an hour here too, not at the next sweep.
     *
     * AIDEV-NOTE: the set belongs to that datasource, never to the JVM: a check against another one reloads (the
     * core datasource-derived binding). A suite that swaps the default datasource per class used
     * to enforce the bans of whichever class loaded the cache first.
     */
    private final DatasourceDerived<Map<String, Long>> cache = new DatasourceDerived<>(this);

    /** The end of a ban without one, in {@link #cache}. */
    private static final long FOR_GOOD = Long.MAX_VALUE;

    // AIDEV-NOTE: the auto-ban budget lives HERE, at the autoBan funnel, so
    // every current and future automatic trigger (threat scorer, reputation
    // policy, ...) is covered without remembering to wire it. One compromised
    // trusted reporter or a spamservice bug must not convert into a mass ban
    // of all visitors: the budget turns that into a bounded incident with a
    // loud log signal. Manual admin bans go through createBan directly and
    // are deliberately never budget-limited.
    private final ArrayDeque<Long> completedAutoBans = new ArrayDeque<>();
    private long budgetSuppressed;
    private boolean budgetWarned;

    /**
     * Whether a firewall call failed since the last full resync, so the kernel sets may lack a stored ban or hold a
     * lifted one; guarded by this object's monitor, where every mutation runs.
     */
    private boolean kernelBehind;

    /** The production shape: the real clock, operator alerts and the background ban writer. */
    BanService(@NonNull NftService nft) {
        this(nft, Now::millis, SecurityNotifier.ALERTS, backgroundWriter(), BanService::otherServersSawASignIn,
            (banId, address, at) -> SharedLifts.INSTANCE.lifted(banId, address, at));
    }

    /** Test constructor: inject the clock the auto-ban budget window uses; writes run inline. */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock) {
        this(nft, clock, SecurityNotifier.ALERTS);
    }

    /** Test constructor: additionally inject the operator-notification sink; writes run inline. */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock,
               @NonNull SecurityNotifier notifier) {
        this(nft, clock, notifier, Runnable::run);
    }

    /** Test constructor: additionally inject where automatic bans run; no other server is asked or told. */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock,
               @NonNull SecurityNotifier notifier, @NonNull Executor writer) {
        this(nft, clock, notifier, writer, address -> false, (banId, address, at) -> { });
    }

    /**
     * @param writer where automatic bans and cache loads run; {@code Runnable::run} makes them
     *               synchronous, which is what a test asserting on the row right after wants
     * @param signedInElsewhere whether another server saw somebody sign in from an address; may take seconds
     * @param lifts told of each lift, after its commit and under this object's monitor, so it may not wait for anything
     */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock, @NonNull SecurityNotifier notifier,
               @NonNull Executor writer, @NonNull Predicate<String> signedInElsewhere, @NonNull LiftSink lifts) {
        this.nft = nft;
        this.clock = clock;
        this.notifier = notifier;
        this.writer = writer;
        this.signedInElsewhere = signedInElsewhere;
        this.lifts = lifts;
    }

    /**
     * @return whether the shared reputation tells of a sign-in from the address; false while the spam service does not
     *         answer, which changes nothing
     */
    private static boolean otherServersSawASignIn(@NonNull String address) {
        SpamserviceClient client = SpamserviceConnection.get().client();
        Reputation reputation = client == null ? null : client.reputation(address);
        Reputation.CategoryEvents signIns = reputation == null ? null
            : reputation.positiveCategory(SIGN_IN_CATEGORY);
        return signIns != null && signIns.count() > 0;
    }

    /** The shared reputation's category of {@link SecurityEventTypes#AUTH_LOGIN_SUCCEEDED}, what stands before its dot. */
    private static final String SIGN_IN_CATEGORY = SecurityEventTypes.AUTH_LOGIN_SUCCEEDED.substring(0,
        SecurityEventTypes.AUTH_LOGIN_SUCCEEDED.indexOf('.'));

    /**
     * The one daemon thread every automatic ban and background cache load runs on.
     *
     * AIDEV-NOTE: an automatic ban is the system's reaction to traffic, never the action of
     * whichever request tripped it, so every task runs detached as system.
     */
    static @NonNull Executor backgroundWriter() {
        return backgroundWriter(JobRunner.createDaemonSerial("ban-writer"));
    }

    /** The ban writer over {@code lane}, a serial lane it owns from here on. */
    static @NonNull Executor backgroundWriter(@NonNull JobRunner lane) {
        // A waiting task holds a permit until it starts, so at most WRITER_QUEUE_CAPACITY wait behind the running one.
        Semaphore room = new Semaphore(WRITER_QUEUE_CAPACITY);
        // AIDEV-NOTE: the first task is the writer's own and never waits for room, as the first task of the one-thread
        // pool this lane replaced was handed straight to its new worker: a cold burst admits one plus the queue.
        AtomicBoolean firstTaken = new AtomicBoolean();
        return task -> {
            boolean waits = !firstTaken.compareAndSet(false, true);
            if (waits && !room.tryAcquire()) {
                throw new RejectedExecutionException("the ban writer queue is full");
            }
            lane.fireAndForget(() -> {
                if (waits) {
                    room.release();
                }
                ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.BAN_WRITER, task);
            });
        };
    }

    NftService nft() {
        return this.nft;
    }

    /**
     * Warm the app-level ban cache synchronously, then reconcile nftables off
     * the critical server boot path. The proxy can enforce from the cache as
     * soon as this method returns even when sudo/nft is unusually slow.
     */
    public void boot() {
        refreshCache();
        if (nft.isEnabled() && this.nftBootStarted.compareAndSet(false, true)) {
            // Its own daemon lane, named exactly "nft-resync": a sudo nft call can be slow, and nothing waits for it.
            this.nftBoot = JobRunner.createDaemonSerial("nft-resync").runAsync(() ->
                ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.NFT_RESYNC, () -> {
                    Blast.log("NFT: background boot reconciliation started");
                    nft.setup(NftService.configuredPorts(), NftService.configuredSshPorts());
                    resyncNftables();
                    Blast.log("NFT: background boot reconciliation finished");
                })).whenComplete((done, failure) -> {
                    if (failure != null) {
                        Blast.log("NFT: background boot reconciliation failed -", failure);
                    }
                });
        }
    }

    /**
     * Puts the drop rules' ports in force again, after a port they cover moved at runtime (SFTP switched on or off,
     * NftService.configuredSshPorts); the banned sets are kept. Never throws, as every nft step here.
     */
    public void portsChanged() {
        if (nft.isEnabled()) {
            nft.setup(NftService.configuredPorts(), NftService.configuredSshPorts());
        }
    }

    // -----------------------------------------------------------------------
    // Hot path
    // -----------------------------------------------------------------------

    /**
     * O(1) check against the cached active-ban set (app-level enforcement
     * only): v4 addresses match exactly, v6 addresses match their /64 key.
     */
    public boolean isBanned(@NonNull String ip) {
        if (!HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return false;
        }
        Map<String, Long> bans = this.currentCache();
        if (bans == null) {
            // Boot warms the cache; this is the early-datasource (or swapped-datasource) retry, and it
            // never runs the query on the caller's (I/O) thread.
            queueCacheLoad();
            return false;
        }
        if (ip.indexOf(':') >= 0) {
            String key = IpLiterals.subnetKey(ip);
            return key != null && stillBanned(bans.get(key));
        }
        return stillBanned(bans.get(ip));
    }

    private static boolean stillBanned(@Nullable Long until) {
        return until != null && until > Now.millis();
    }

    // -----------------------------------------------------------------------
    // Mutations
    // -----------------------------------------------------------------------

    /**
     * Automatic-ban entry point of what THIS server saw (threat scorer): create a ban that lasts as {@link BanLadder}
     * says, for the caller's reason, in the scope the event type names. Idempotent
     * for an actor already banned IN THAT SCOPE, a no-op when bans are disabled, and subject
     * to the global {@code security.auto_ban_budget_per_hour} budget.
     *
     * Returns before the ban exists: the lookup, the row and the kernel element are the ban
     * writer's work (see the class note), and {@link #awaitPendingWrites} is the seam for a
     * caller that must observe the row.
     *
     * @param suspect who may be behind it
     * @param reason  what was seen, in words; the ban's own reason also says which time this is
     */
    public void autoBan(@NonNull String ip, @Nullable String eventType, BanLadder.@NonNull Suspect suspect,
                        @NonNull String reason) {
        this.queueAutoBan(ip, eventType, suspect, LIFT_HOLDS, reason);
    }

    /**
     * {@link #autoBan} over what the shared database holds ({@link ReputationBanPolicy}), this server's own reports
     * included.
     *
     * AIDEV-NOTE: a person's lift takes this server's own reports back ({@link SharedLifts}) but no other server's, so
     * it holds these bans off for as long as the reports of before the lift still count; a day would let another
     * server's verdict ban the lifted address again.
     *
     * @param counted over how long the shared database counts reports, as its answer said
     */
    void reputationBan(@NonNull String ip, BanLadder.@NonNull Suspect suspect, @NonNull Duration counted,
                       @NonNull String reason) {
        this.queueAutoBan(ip, REPUTATION, suspect, counted.compareTo(LIFT_HOLDS) > 0 ? counted : LIFT_HOLDS, reason);
    }

    private void queueAutoBan(@NonNull String ip, @Nullable String eventType, BanLadder.@NonNull Suspect suspect,
                              @NonNull Duration liftHolds, @NonNull String reason) {
        if (!HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return;
        }
        String trimmed = ip.trim();
        // Screened in memory on the caller's thread: a protected or unparseable target never
        // occupies the writer.
        String problem = protectionProblem(trimmed);
        if (problem != null) {
            logRefusalThrottled(ip, problem);
            return;
        }
        String normalized = normalizeBanTarget(trimmed);
        if (normalized == null) {
            logRefusalThrottled(ip, "not a literal IP address");
            return;
        }
        BanScope scope = BanScope.forEventType(eventType);
        String queueKey = scope.token() + " " + normalized;
        if (!this.queuedAutoBans.add(queueKey)) {
            return;   // this actor's ban in this scope is already on its way
        }
        try {
            this.writer.execute(() -> {
                try {
                    writeAutoBan(ip, normalized, eventType, scope, suspect, liftHolds, reason);
                } catch (RuntimeException failure) {
                    Blast.log("BANS: auto-ban failed for", ip, "-", failure.getMessage());
                } finally {
                    this.queuedAutoBans.remove(queueKey);
                }
            });
        } catch (RejectedExecutionException full) {
            this.queuedAutoBans.remove(queueKey);
            noteDroppedAutoBan(normalized);
        }
    }

    /** The writer half of {@link #autoBan}: dedupe per scope, spend the budget, create the row. */
    private void writeAutoBan(@NonNull String ip, @NonNull String normalized,
                              @Nullable String eventType, @NonNull BanScope scope,
                              BanLadder.@NonNull Suspect suspect, @NonNull Duration liftHolds,
                              @NonNull String reason) {
        BanModel bans = Models.get(BanModel.class);
        if (findActiveBan(bans, normalized, scope) != null) {
            return;
        }
        // Outside the monitor: another server may be asked, and an administrator's ban must not wait for its answer.
        String known = whoIsKnownAt(normalized, suspect);
        if (known != null) {
            logRefusalThrottled(ip, known);
            return;
        }
        int exhaustedBudget = 0;
        boolean banned = false;
        synchronized (this) {
            // AIDEV-NOTE: the dedupe is PER SCOPE. It used to find any active row for the
            // address, so a web ban from hostname scanning silently suppressed the SSH ban
            // for the same actor's brute force (and vice versa) -- the kernel set for the
            // other scope never got the element.
            if (findActiveBan(bans, normalized, scope) != null) {
                return;
            }
            if (isLiftedWithin(liftHolds, bans, normalized, scope)) {
                logRefusalThrottled(ip, "a person lifted its last ban within the last " + liftHolds.toHours() + " h");
                return;
            }

            long now = this.clock.getAsLong();
            int budget = configuredAutoBanBudget();
            pruneAutoBanBudget(now, budget);
            if (this.completedAutoBans.size() >= budget) {
                this.budgetSuppressed++;
                if (!this.budgetWarned) {
                    this.budgetWarned = true;
                    exhaustedBudget = budget;
                    Blast.slog("security.auto_ban_budget_exceeded", Map.of("budget", budget));
                    Blast.log("BANS: global auto-ban budget of", budget,
                        "per sliding hour EXHAUSTED; further automatic bans are SUPPRESSED"
                            + " (possible trigger runaway or event poisoning)");
                }
            } else {
                try {
                    Earlier earlier = earlierBans(bans, normalized, scope);
                    int step = REPUTATION.equals(eventType) ? BanLadder.reportedStep(suspect)
                        : BanLadder.stepOf(suspect, earlier.step(), earlier.count());
                    createBanNormalized(bans, normalized, reasonOf(reason, earlier.count() + 1), BanModel.SOURCE_AUTO,
                        eventType, scope, BanLadder.lengthOf(suspect, step), step, true);
                    this.completedAutoBans.addLast(now);
                    banned = true;
                } catch (RuntimeException e) {
                    Blast.log("BANS: auto-ban failed for", ip, "-", e.getMessage());
                }
            }
        }
        if (exhaustedBudget > 0) {
            notifyBudgetExhausted(exhaustedBudget);
        }
        if (banned) {
            tellOtherServers(normalized, eventType, scope, suspect);
        }
    }

    /**
     * @return why the people known at an address spare it this ban, null when none do; may ask another server, which it
     *         does only where its answer can matter: a sign-in at a site spares nobody what only a program does
     */
    private @Nullable String whoIsKnownAt(@NonNull String normalized, BanLadder.@NonNull Suspect suspect) {
        Microcopy known = ProtectedVisitors.knownRefusal(normalized, suspect);
        if (known == null && suspect == BanLadder.Suspect.PERHAPS_A_PERSON
                && this.signedInElsewhere.test(addressOf(normalized))) {
            known = ProtectedVisitors.KNOWN_ELSEWHERE;
        }
        return known == null ? null : HohenheimViolations.textOf(known);
    }

    /**
     * Reports a ban over what only a program does as one event of its own, so the servers sharing the reputation ban
     * the address at its next request there.
     *
     * AIDEV-NOTE: web bans alone, as a reputation ban refuses traffic to the proxy: who hammered SSH was never declared
     * unwelcome at a site ({@link BanScope}). A ban another server's evidence made is never reported: two servers would
     * keep each other's bans alive. A person's lift takes the event back ({@link SharedLifts}).
     */
    private static void tellOtherServers(@NonNull String normalized, @Nullable String eventType,
                                         @NonNull BanScope scope, BanLadder.@NonNull Suspect suspect) {
        if (suspect == BanLadder.Suspect.PROGRAM && scope == BanScope.WEB && eventType != null
                && !REPUTATION.equals(eventType)) {
            SecurityEvents.report(SecurityEventTypes.ATTACKER_BANNED, addressOf(normalized),
                Map.of(SharedReports.EVIDENCE_DETAIL, eventType));
        }
    }

    /** @return the address a ban's key names: itself, or the first of an IPv6 /64 */
    static @NonNull String addressOf(@NonNull String normalized) {
        int prefix = normalized.indexOf('/');
        return prefix < 0 ? normalized : normalized.substring(0, prefix);
    }

    /**
     * The automatic bans of an actor in a scope that still count against it.
     *
     * @param count how many ended within {@link BanLadder#REMEMBERED}
     * @param step  the highest step among them, -1 for none
     */
    private record Earlier(int count, int step) {
    }

    /**
     * AIDEV-NOTE: a ban a person lifted was a mistake and counts for nothing, a person's own ban says nothing of what
     * the address did here, one over a shared reputation says what it did at another server, and a ban from before the
     * ladder counts as its lowest step, how sure it was not being stored; their number still counts (BanLadder.stepOf).
     */
    private static @NonNull Earlier earlierBans(@NonNull BanModel bans, @NonNull String normalized,
                                                @NonNull BanScope scope) {
        int count = 0;
        int step = -1;
        for (Row row : bans.find().where(BanModel.IP.eq(normalized)).where(BanModel.SOURCE.eq(BanModel.SOURCE_AUTO))
                .where(BanModel.LIFTED_AT.isNull())
                .where(BanModel.EXPIRES_AT.gt(Now.instant().minus(BanLadder.REMEMBERED))).all()) {
            if (BanScope.fromToken(row.get(BanModel.SCOPE)) == scope
                    && !REPUTATION.equals(row.get(BanModel.EVENT_TYPE))) {
                count++;
                step = Math.max(step, Objects.requireNonNullElse(row.get(BanModel.STEP), 0));
            }
        }
        return new Earlier(count, step);
    }

    /** @return what was seen, and from the second ban within a year on which time this is */
    private static @NonNull String reasonOf(@NonNull String seen, int time) {
        return time < 2 ? seen : HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of("again")
            .withArg("cause", seen).withArg("count", time));
    }

    /**
     * @return whether this actor's newest ban in the scope was lifted within {@code holds}; only a person lifts,
     *         and a ban a person made since is the newer one, which ends the hold
     */
    private static boolean isLiftedWithin(@NonNull Duration holds, @NonNull BanModel bans, @NonNull String normalized,
                                          @NonNull BanScope scope) {
        Row lifted = bans.find().where(BanModel.IP.eq(normalized))
            .where(BanModel.LIFTED_AT.gt(Now.instant().minus(holds)))
            .all().stream().filter(row -> BanScope.fromToken(row.get(BanModel.SCOPE)) == scope)
            .max(Comparator.comparingInt(row -> row.get(BanModel.ID))).orElse(null);
        return lifted != null && bans.find().where(BanModel.IP.eq(normalized))
            .where(BanModel.ID.gt(lifted.get(BanModel.ID))).all().stream()
            .noneMatch(row -> BanScope.fromToken(row.get(BanModel.SCOPE)) == scope);
    }

    /** A full writer queue drops the ban (the actor keeps scoring and retries) and says so. */
    private void noteDroppedAutoBan(@NonNull String normalized) {
        long dropped = this.droppedAutoBans.incrementAndGet();
        long now = Now.millis();
        if (now - this.lastDropLogMs >= REFUSAL_LOG_THROTTLE_MS) {
            this.lastDropLogMs = now;
            Blast.log("BANS: ban writer queue full; automatic ban of", normalized,
                "dropped (" + dropped + " dropped so far) -- the actor stays scored and will"
                    + " trigger again");
        }
    }

    /**
     * Block until every automatic ban and cache load queued so far has been written.
     *
     * @throws IllegalStateException when the writer does not drain within ten seconds
     */
    public void awaitPendingWrites() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        try {
            this.writer.execute(drained::countDown);
        } catch (RejectedExecutionException full) {
            throw new IllegalStateException("the ban writer queue is full");
        }
        if (!drained.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the ban writer did not drain within 10s");
        }
    }

    /**
     * Global sliding-hour auto-ban budget over successfully completed unique rows.
     */
    private int configuredAutoBanBudget() {
        Integer configured = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR);
        return Math.max(1, configured != null ? configured : 50);
    }

    /**
     * The automatic-ban budget as it stands now: whether the last hour spent it and how many bans it skipped since.
     *
     * @param budget  the most automatic bans one sliding hour may make
     * @param made    how many the last hour made
     * @param skipped how many were skipped since the budget ran out; 0 once it has room again
     */
    public record AutoBanBudget(int budget, int made, long skipped) {

        /** @return whether new automatic bans are skipped right now */
        public boolean exhausted() {
            return this.made >= this.budget;
        }
    }

    /** @return the budget now, the window pruned to the last hour first (AUTO_BAN_BUDGET_EXHAUSTED's condition) */
    public synchronized @NonNull AutoBanBudget autoBanBudget() {
        int budget = configuredAutoBanBudget();
        pruneAutoBanBudget(this.clock.getAsLong(), budget);
        return new AutoBanBudget(budget, this.completedAutoBans.size(), this.budgetSuppressed);
    }

    private void pruneAutoBanBudget(long now, int budget) {
        long cutoff = now - AUTO_BAN_WINDOW_MS;
        while (!this.completedAutoBans.isEmpty()
                && this.completedAutoBans.peekFirst() <= cutoff) {
            this.completedAutoBans.removeFirst();
        }
        if (this.completedAutoBans.size() < budget && this.budgetWarned) {
            if (this.budgetSuppressed > 0) {
                Blast.log("BANS: auto-ban budget available again -",
                    this.budgetSuppressed, "automatic ban(s) were suppressed");
            }
            this.budgetSuppressed = 0;
            this.budgetWarned = false;
        }
    }

    private void notifyBudgetExhausted(int budget) {
        try {
            this.notifier.send(NotificationEvents.AUTO_BAN_BUDGET_EXHAUSTED,
                HohenheimMicrocopy.ALERT.of("auto_ban_budget_subject"),
                HohenheimMicrocopy.ALERT.of("auto_ban_budget_body").withArg("budget", budget));
        } catch (RuntimeException e) {
            Blast.log("BANS: could not send budget-exhaustion notification -",
                e.getMessage());
        }
    }

    /**
     * Create a web-scoped ban (null ttl = permanent). Returns the existing active web
     * row when the IP is already banned there.
     *
     * @throws IllegalArgumentException when the IP is unparseable or protected
     *         (loopback/private/link-local or one of this installation's own addresses)
     */
    public synchronized @NonNull Row createBan(@NonNull String ip, @Nullable String reason,
                                               @NonNull String source,
                                               @Nullable String eventType,
                                               @Nullable Duration ttl) {
        return createBan(ip, reason, source, eventType, BanScope.WEB, ttl);
    }

    /**
     * Create a ban in an explicit enforcement scope (null ttl = permanent). Returns the
     * existing active row when the IP is already banned IN THAT SCOPE: the two scopes are two
     * kernel sets and two refusals, so a web ban never stands in for an SSH one or the other
     * way around, and each is lifted on its own.
     *
     * @throws IllegalArgumentException when the IP is unparseable or protected
     */
    public synchronized @NonNull Row createBan(@NonNull String ip, @Nullable String reason,
                                               @NonNull String source,
                                               @Nullable String eventType,
                                               @NonNull BanScope scope,
                                               @Nullable Duration ttl) {
        String normalized = bannableTarget(ip);

        BanModel bans = Models.get(BanModel.class);
        Row existing = findActiveBan(bans, normalized, scope);
        if (existing != null) {
            return existing;
        }

        return createBanNormalized(bans, normalized, reason, source, eventType, scope, ttl, null, false);
    }

    /**
     * @return the key a ban of the address stores: v4 as given, v6 as its /64
     * @throws IllegalArgumentException when the IP is unparseable or protected
     */
    private static @NonNull String bannableTarget(@NonNull String ip) {
        String trimmed = ip.trim();
        String problem = protectionProblem(trimmed);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        // Non-null: protectionProblem already refused unnormalizable values.
        return Objects.requireNonNull(normalizeBanTarget(trimmed));
    }

    private @NonNull Row createBanNormalized(@NonNull BanModel bans, @NonNull String normalized,
                                             @Nullable String reason, @NonNull String source,
                                             @Nullable String eventType, @NonNull BanScope scope,
                                             @Nullable Duration ttl, @Nullable Integer step,
                                             boolean rollbackOnNftFailure) {
        Row row = savedBan(bans, normalized, reason, source, eventType, scope, ttl, step);
        boolean nftApplied = nft.addBan(scope, normalized, ttlSeconds(ttl));
        if (!nftApplied && rollbackOnNftFailure) {
            if (!bans.delete(row)) {
                throw new IllegalStateException("Could not roll back ban after nftables failure");
            }
            recache(normalized);
            throw new IllegalStateException("nftables rejected the automatic ban");
        }
        this.kernelBehind |= !nftApplied;
        recache(normalized);
        Blast.log("BANS: banned", normalized, "(" + source + "/" + scope.token() + ")",
            ttl != null ? "for " + ttl : "permanently");
        return row;
    }

    /** @return the new active ban row, saved; the kernel is not told */
    private static @NonNull Row savedBan(@NonNull BanModel bans, @NonNull String normalized, @Nullable String reason,
                                         @NonNull String source, @Nullable String eventType, @NonNull BanScope scope,
                                         @Nullable Duration ttl, @Nullable Integer step) {
        Instant now = Now.instant();
        Row row = bans.createEmptyRow();
        row.set(BanModel.IP, normalized);
        row.set(BanModel.REASON, truncate(reason, 255));
        row.set(BanModel.SOURCE, source);
        row.set(BanModel.EVENT_TYPE, eventType);
        row.set(BanModel.SCOPE, scope.token());
        row.set(BanModel.EXPIRES_AT, ttl != null ? now.plus(ttl) : null);
        row.set(BanModel.STEP, step);
        row.set(BanModel.ACTIVE, true);
        bans.save(row);
        return row;
    }

    private static @Nullable Long ttlSeconds(@Nullable Duration ttl) {
        return ttl != null ? ttl.toSeconds() : null;
    }

    /**
     * Bans an address in a scope anew (null ttl = permanent): every ban of it in force there is lifted and the new one
     * written in ONE transaction, so the stored bans never pass through a moment without one; the kernel element is
     * replaced after the commit.
     *
     * AIDEV-NOTE: the kernel keeps an element's first timeout when it is added again, so a replaced ban's element is
     * deleted and added. A firewall refusing either leaves the kernel behind the table until {@link #reconcileKernel}
     * (the security sweep) resyncs it; the proxy's own refusal reads the table and holds meanwhile.
     *
     * @param liftedBy who the replaced bans are lifted by
     * @throws IllegalArgumentException when the IP is unparseable or protected
     */
    public synchronized @NonNull Row banAgain(@NonNull String ip, @Nullable String reason, @NonNull String source,
                                              @NonNull BanScope scope, @Nullable Duration ttl,
                                              @Nullable String liftedBy) {
        String normalized = bannableTarget(ip);
        BanModel bans = Models.get(BanModel.class);
        Datasource datasource = bans.getResolvedDatasource();
        Row[] made = new Row[1];
        datasource.withTransaction(transaction -> {
            List<Row> replaced = activeBans(bans, normalized, scope);
            for (Row ban : replaced) {
                stampLifted(bans, ban, liftedBy);
            }
            made[0] = savedBan(bans, normalized, reason, source, null, scope, ttl, null);
            datasource.afterTransactionDecision(decision -> {
                if (decision == Truth.FALSE) return;
                synchronized (this) {
                    // A lost reply can hide a durable ban. Only the table may tell the sweep what to program.
                    if (decision == Truth.UNDECIDED) this.kernelBehind = true;
                    recache(normalized);
                    if (decision == Truth.TRUE) replaceElement(scope, normalized, ttl, !replaced.isEmpty());
                }
            });
        });
        Blast.log("BANS: banned", normalized, "again (" + source + "/" + scope.token() + ")",
            ttl != null ? "for " + ttl : "permanently");
        return made[0];
    }

    /** Programs the kernel for a ban written anew, deleting the element of the bans it replaced first. */
    private synchronized void replaceElement(@NonNull BanScope scope, @NonNull String normalized,
                                             @Nullable Duration ttl, boolean replaced) {
        boolean removed = !replaced || nft.removeBan(scope, normalized);
        boolean added = nft.addBan(scope, normalized, ttlSeconds(ttl));
        this.kernelBehind |= !(removed && added);
    }

    /** The active, unexpired row banning this key in this scope (a pre-scope row is WEB). */
    private static @Nullable Row findActiveBan(@NonNull BanModel bans, @NonNull String normalized,
                                               @NonNull BanScope scope) {
        List<Row> active = activeBans(bans, normalized, scope);
        return active.isEmpty() ? null : active.getFirst();
    }

    /** @return every active, unexpired row banning this key in this scope (a pre-scope row is WEB) */
    private static @NonNull List<Row> activeBans(@NonNull BanModel bans, @NonNull String normalized,
                                                 @NonNull BanScope scope) {
        List<Row> active = new ArrayList<>();
        for (Row row : bans.find()
                .where(BanModel.IP.eq(normalized))
                .where(BanModel.ACTIVE.eq(true))
                .all()) {
            if (BanModel.blockedNow(row, Now.instant()) && BanScope.fromToken(row.get(BanModel.SCOPE)) == scope) {
                active.add(row);
            }
        }
        return active;
    }

    /**
     * Lift an active ban: stamps the lift columns on the ban row and removes the kernel
     * element. The last ban of an address lifted, the servers sharing the reputation are told.
     *
     * AIDEV-NOTE: the ban row's lift columns are the trail (BanParts declares no update or
     * delete writer), and their targeted update records one change for the ban, as every
     * update of a captured field does. A targeted statement, not a whole-row save: the
     * caller's row may be stale, and {@code lifted_by} carries the actor.
     */
    public synchronized void lift(@NonNull Row ban, @Nullable String liftedBy) {
        BanModel bans = Models.get(BanModel.class);
        if (ban.get(BanModel.ID) == null) {
            return;
        }
        Instant at = stampLifted(bans, ban, liftedBy);
        noLongerRefused(bans, ban);
        String ip = ban.get(BanModel.IP);
        if (ip != null && blockingNow(ip).isEmpty()) {
            int id = ban.get(BanModel.ID);
            bans.getResolvedDatasource().afterCommit(() -> this.lifts.lifted(id, addressOf(ip), at));
        }
    }

    /** Takes a ban that ended out of the kernel, where no other ban of its scope holds the address, and the cache. */
    private void noLongerRefused(@NonNull BanModel bans, @NonNull Row ban) {
        String ip = ban.get(BanModel.IP);
        if (ip == null) {
            return;
        }
        BanScope scope = scopeOf(ban);
        if (scope != null && findActiveBan(bans, ip, scope) == null) {
            this.kernelBehind |= !nft.removeBan(scope, ip);
        }
        recache(ip);
    }

    /**
     * Stamps the lift columns on the stored ban by its id; the kernel is not told.
     *
     * @return when it was lifted
     */
    private static @NonNull Instant stampLifted(@NonNull BanModel bans, @NonNull Row ban, @Nullable String liftedBy) {
        Instant at = Now.instant();
        bans.find().where(BanModel.ID.eq(Objects.requireNonNull(ban.get(BanModel.ID), "a stored ban")))
            .assign(BanModel.ACTIVE, false)
            .assign(BanModel.LIFTED_AT, at)
            .assign(BanModel.LIFTED_BY, truncate(liftedBy, 200))
            .updateAll();
        return at;
    }

    /** @return the bans in force over the shared reputation */
    @NonNull List<Row> reputationBans() {
        Instant now = Now.instant();
        return Models.get(BanModel.class).find().noCache().where(BanModel.ACTIVE.eq(true))
            .where(BanModel.EVENT_TYPE.eq(REPUTATION)).all().stream()
            .filter(ban -> BanModel.blockedNow(ban, now)).toList();
    }

    /**
     * Ends a ban over the shared reputation whose reports were taken back: it runs out now. No lift is stamped, since
     * only a person lifts and a lift holds later bans off.
     */
    synchronized void endReputationBan(@NonNull Row ban) {
        BanModel bans = Models.get(BanModel.class);
        int ended = bans.find().where(BanModel.ID.eq(ban.get(BanModel.ID))).where(BanModel.ACTIVE.eq(true))
            .assign(BanModel.ACTIVE, false)
            .assign(BanModel.EXPIRES_AT, Now.instant())
            .updateAll();
        if (ended > 0) {
            noLongerRefused(bans, ban);
            Blast.log("BANS: the reputation ban of", ban.get(BanModel.IP), "ended, its reports were taken back");
        }
    }

    /** All active, unexpired ban rows. */
    public @NonNull List<Row> listActive() {
        BanModel bans = Models.get(BanModel.class);
        List<Row> result = new ArrayList<>();
        Instant now = Now.instant();
        for (Row row : bans.find().noCache().where(BanModel.ACTIVE.eq(true)).all()) {
            if (BanModel.blockedNow(row, now)) {
                result.add(row);
            }
        }
        return result;
    }

    /**
     * @return the bans blocking the address now, in every scope, the address normalized as a ban stores it (an IPv6
     *     address as its /64); none for text no ban could name
     */
    public @NonNull List<Row> blockingNow(@NonNull String ip) {
        String normalized = normalizeBanTarget(ip.trim());
        if (normalized == null) {
            return List.of();
        }
        List<Row> result = new ArrayList<>();
        for (Row row : Models.get(BanModel.class).find().where(BanModel.IP.eq(normalized)).all()) {
            if (BanModel.blockedNow(row, Now.instant())) {
                result.add(row);
            }
        }
        return result;
    }

    /**
     * Deactivate expired DB rows (the kernel already timed their elements out) and drop them from the cache, which
     * stopped refusing them when they ended. Called by the sweeper task.
     *
     * @return the number of rows deactivated
     */
    public synchronized int deactivateExpired() {
        BanModel bans = Models.get(BanModel.class);
        int updated = bans.find()
            .where(BanModel.ACTIVE.eq(true))
            .where(BanModel.EXPIRES_AT.isNotNull())
            .where(BanModel.EXPIRES_AT.lte(Now.instant()))
            .assign(BanModel.ACTIVE, false)
            .updateAll();
        Map<String, Long> cached = this.currentCache();
        if (cached != null) {
            cached.values().removeIf(until -> !stillBanned(until));
        }
        return updated;
    }

    /** Flush both kernel sets and re-add every active DB ban with its remaining ttl. */
    public synchronized void resyncNftables() {
        List<NftService.ActiveBan> active = new ArrayList<>();
        Instant now = Now.instant();
        for (Row row : listActive()) {
            String ip = row.get(BanModel.IP);
            BanScope scope = scopeOf(row);
            if (ip == null || scope == null) {
                continue;
            }
            Instant expires = row.get(BanModel.EXPIRES_AT);
            Long ttl = expires != null ? Math.max(1, Duration.between(now, expires).toSeconds()) : null;
            active.add(new NftService.ActiveBan(scope, ip, ttl));
        }
        this.kernelBehind = !nft.resync(active);
    }

    /**
     * Resyncs the kernel sets when a firewall call failed since the last resync, so they end holding every stored ban
     * and no lifted one. Called by the security sweep.
     *
     * @return whether it resynced
     */
    public synchronized boolean reconcileKernel() {
        if (!this.kernelBehind) {
            return false;
        }
        resyncNftables();
        return true;
    }

    /**
     * The enforcement scope of a stored ban row, FAIL-CLOSED: a token this build does not
     * know is programmed nowhere and says so, because there is no safe superset -- guessing
     * WEB would silently drop an unknown-scoped actor off customer websites, and guessing
     * SSH would silently stop refusing it there.
     *
     * @return the scope, or null when the stored token is unknown
     */
    private static @Nullable BanScope scopeOf(@NonNull Row ban) {
        String token = ban.get(BanModel.SCOPE);
        BanScope scope = BanScope.fromToken(token);
        if (scope == null) {
            Blast.log("BANS: ban", ban.get(BanModel.IP), "carries an unknown scope",
                "'" + token + "' and is enforced NOWHERE; lift it or upgrade the controller");
        }
        return scope;
    }

    /** Test seam: wait for the one background boot reconciliation. */
    void awaitNftBootForTests() throws InterruptedException {
        CompletableFuture<Void> boot = this.nftBoot;
        if (boot != null) {
            try {
                boot.get(5, TimeUnit.SECONDS);
            } catch (TimeoutException running) {
                throw new IllegalStateException("nft boot reconciliation did not finish");
            } catch (ExecutionException failed) {
                // Reported where it ran; the test reads its effects.
            }
        }
    }

    // -----------------------------------------------------------------------
    // Cache
    // -----------------------------------------------------------------------

    /** Reads every active web ban into the memory anew: at boot, and where nothing is loaded. */
    public synchronized void refreshCache() {
        try {
            // WEB scope only: this cache IS the proxy's HTTP/TLS refusal, and an SSH
            // brute-forcer was never declared unwelcome on a customer's website.
            this.cache.refresh(Models.get(BanModel.class).getResolvedDatasource(), resolved ->
                Db.supply(resolved, () -> {
                    Map<String, Long> ends = new ConcurrentHashMap<>();
                    for (Row row : listActive()) {
                        String ip = row.get(BanModel.IP);
                        if (ip != null && BanScope.WEB == BanScope.fromToken(row.get(BanModel.SCOPE))) {
                            ends.merge(ip, endOf(row), Math::max);
                        }
                    }
                    return ends;
                }));
        } catch (RuntimeException e) {
            Blast.log("BANS: cache refresh failed -", e.getMessage());
        }
    }

    /**
     * Rereads one address's web bans after a write of one, whatever the table holds beside it. A read that fails
     * forgets everything, since the write may be durable: the next check loads it all again.
     */
    private void recache(@NonNull String normalized) {
        Map<String, Long> cached = this.currentCache();
        if (cached == null) {
            refreshCache();
            return;
        }
        try {
            BanModel bans = Models.get(BanModel.class);
            Long until = Db.supply(bans.getResolvedDatasource(), () ->
                activeBans(bans, normalized, BanScope.WEB).stream().map(BanService::endOf).max(Long::compare)
                    .orElse(null));
            if (until == null) {
                cached.remove(normalized);
            } else {
                cached.put(normalized, until);
            }
        } catch (RuntimeException e) {
            this.cache.clear();
            Blast.log("BANS: the ban of", normalized, "could not be reread -", e.getMessage());
        }
    }

    private static @NonNull Long endOf(@NonNull Row ban) {
        Instant expires = ban.get(BanModel.EXPIRES_AT);
        return expires == null ? FOR_GOOD : expires.toEpochMilli();
    }

    /** Load the cache on the writer, at most one load queued at a time. */
    private void queueCacheLoad() {
        if (!this.refreshQueued.compareAndSet(false, true)) {
            return;
        }
        try {
            this.writer.execute(() -> {
                try {
                    if (this.currentCache() == null) {
                        refreshCache();
                    }
                } finally {
                    this.refreshQueued.set(false);
                }
            });
        } catch (RejectedExecutionException full) {
            this.refreshQueued.set(false);
        }
    }

    /** Test seam: forget the cached set so the next check reloads from the DB. */
    void invalidateCache() {
        this.cache.clear();
    }

    /** @return the loaded bans when it was read from the datasource BanModel resolves to now, else null */
    private @Nullable Map<String, Long> currentCache() {
        BanModel model = Models.get(BanModel.class);
        return model.resolvesDatasource() ? this.cache.peek(model.getResolvedDatasource()) : null;
    }

    // -----------------------------------------------------------------------
    // Safety
    // -----------------------------------------------------------------------

    /**
     * The stored/enforced key of a ban target: v4 stays the exact (canonical)
     * address, a v6 address (or an already-keyed {@code <network>/64}) becomes
     * its canonical /64 CIDR string.
     *
     * @return the normalized key, or null when the value is not bannable text
     */
    static @Nullable String normalizeBanTarget(@NonNull String ip) {
        String trimmed = ip.trim();
        String suffix = "/" + IpLiterals.V6_SUBNET_PREFIX;
        if (trimmed.indexOf(':') >= 0 && trimmed.endsWith(suffix)) {
            byte[] network = IpLiterals.parse(
                trimmed.substring(0, trimmed.length() - suffix.length()));
            return network != null && network.length == 16
                ? IpLiterals.formatV6Subnet(network) : null;
        }
        return IpLiterals.subnetKey(trimmed);
    }

    /**
     * CRITICAL SAFETY: never ban an address that is this installation's own
     * ({@link ProtectedVisitors}: loopback, local networks, its own addresses,
     * the {@code security.never_ban} allowlist, every linked server) -- a
     * poisoned or misread client IP must not be able to firewall the operator
     * (or the server itself) out. The literal pre-check guarantees no DNS
     * lookup ever happens on this path. A v6 target is judged as its whole
     * /64: one protected address inside the range vetoes the range.
     *
     * @return a refusal reason for the log, or null when the IP may be banned
     */
    public static @Nullable String protectionProblem(@NonNull String ip) {
        Microcopy refusal = protection(ip);
        return refusal == null ? null : HohenheimViolations.textOf(refusal);
    }

    /** @return {@link #protectionProblem} as words for whoever reads it, null when the IP may be banned */
    public static @Nullable Microcopy protection(@NonNull String ip) {
        if (ip.isBlank()) {
            return HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_empty");
        }
        String key = normalizeBanTarget(ip);
        int slash = key == null ? -1 : key.indexOf('/');
        byte[] address = IpLiterals.parse(slash < 0 ? key : key.substring(0, slash));
        return address == null ? HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_not_literal")
            : ProtectedVisitors.refusal(address);
    }

    // Per-IP refusal-log throttle so a scanning loop cannot flood the log.
    private static final long REFUSAL_LOG_THROTTLE_MS = 60_000;
    private static final ConcurrentHashMap<String, Long> refusalLogTimes = new ConcurrentHashMap<>();

    private static void logRefusalThrottled(@NonNull String ip, @Nullable String reason) {
        long now = Now.millis();
        Long last = refusalLogTimes.get(ip);
        if (last != null && now - last < REFUSAL_LOG_THROTTLE_MS) {
            return;
        }
        refusalLogTimes.put(ip, now);
        if (refusalLogTimes.size() > 4096) {
            refusalLogTimes.clear();
        }
        Blast.log("BANS: over-threshold IP", ip, "stays UNENFORCED -", reason);
    }

    private static @Nullable String truncate(@Nullable String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
