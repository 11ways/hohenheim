package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.typed.eval.Truth;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.spamservice.client.SiteProbes;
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
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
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
import java.util.function.Function;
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
 * CIDR scans). In a /64 a server of ours shares with strangers the key is the
 * exact v6 address ({@link ProtectedVisitors#keyOf}).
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

    /**
     * Where a person's lift goes once no ban of the address is left in its scope: to the servers sharing the reputation
     * ({@link SharedLifts#lifted}).
     */
    interface LiftSink {
        void lifted(int banId, @NonNull String address, @NonNull BanScope scope, boolean alone, @NonNull Instant at);
    }

    private final LiftSink lifts;

    /** Whether another server the spam service trusts saw somebody sign in from an address; asked on the ban writer. */
    private final SignInsElsewhere signedInElsewhere;

    /** What other servers told the shared reputation of who signed in from an address. */
    interface SignInsElsewhere {

        /**
         * @param ofTheHouse whether only a sign-in at a server's panel, SSH or SFTP counts, and none at a site
         * @return whether another server saw one; may take seconds
         */
        boolean saw(@NonNull String address, boolean ofTheHouse);
    }

    /** Who comes through an address; asked on the ban writer and by the security sweep. */
    private final AddressUses uses;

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
     * AIDEV-NOTE: the map belongs to that datasource, never to the JVM: a check against another one reloads (the
     * core datasource-derived binding). A suite that swaps the default datasource per class used
     * to enforce the bans of whichever class loaded the cache first.
     */
    private final DatasourceDerived<Map<String, Refused>> cache = new DatasourceDerived<>(this);

    /**
     * When an address banned at the proxy is free again, null where nothing bans it so.
     *
     * @param sites      from the sites, over a ban of them or of everything
     * @param everything from everything, UDP included
     */
    private record Refused(@Nullable Long sites, @Nullable Long everything) {

        static final Refused NOTHING = new Refused(null, null);

        @NonNull Refused with(@NonNull Row ban) {
            BanScope scope = BanScope.fromToken(ban.get(BanModel.SCOPE));
            if (scope == null) {
                return this;
            }
            return new Refused(scope.covers(BanScope.WEB) ? later(this.sites, endOf(ban)) : this.sites,
                scope == BanScope.EVERYTHING ? later(this.everything, endOf(ban)) : this.everything);
        }

        private static @NonNull Long later(@Nullable Long known, @NonNull Long end) {
            return known == null ? end : Math.max(known, end);
        }
    }

    /** The end of a ban without one, in {@link #cache}. */
    private static final long FOR_GOOD = Long.MAX_VALUE;

    // AIDEV-NOTE: the auto-ban budget lives HERE, at the autoBan funnel, so
    // every current and future automatic trigger (threat scorer, reputation
    // policy, ...) is covered without remembering to wire it. One compromised
    // trusted reporter or a spamservice bug must not convert into a mass ban
    // of all visitors: the budget turns that into a bounded incident with a
    // loud log signal. Manual admin bans go through createBan directly and
    // are deliberately never budget-limited, and neither is a ban of an address
    // that was established to do nothing but attack (attackerBan): fifty of
    // those in an hour are fifty attackers, and the fifty-first is one too.
    //
    // AIDEV-NOTE: two budgets, never one: a busy hour on another server must not use up what this server may ban over
    // what it sees itself, and its own attackers must not hold up what the others found.
    private final HourlyBudget own = new HourlyBudget(HohenheimSettings.Security.AUTO_BAN_BUDGET_PER_HOUR, "auto_ban");
    private final HourlyBudget shared = new HourlyBudget(HohenheimSettings.Security.SHARED_BAN_BUDGET_PER_HOUR,
        "shared_ban");

    /** One sliding hour of automatic bans; guarded by the ban service's monitor. */
    private static final class HourlyBudget {

        private final SettingDefinition<Integer> setting;

        /** What its log line and its alert's copy keys begin with. */
        private final String name;
        private final ArrayDeque<Long> made = new ArrayDeque<>();
        private long suppressed;
        private boolean warned;

        private HourlyBudget(@NonNull SettingDefinition<Integer> setting, @NonNull String name) {
            this.setting = setting;
            this.name = name;
        }

        private int allowed() {
            return Math.max(1, Zenit.SETTINGS_VALUES.getValue(this.setting));
        }

        private void prune(long now) {
            long cutoff = now - AUTO_BAN_WINDOW_MS;
            while (!this.made.isEmpty() && this.made.peekFirst() <= cutoff) {
                this.made.removeFirst();
            }
            if (this.made.size() < this.allowed() && this.warned) {
                if (this.suppressed > 0) {
                    Blast.log("BANS: the budget", this.name, "is available again -", this.suppressed,
                        "automatic ban(s) were suppressed");
                }
                this.suppressed = 0;
                this.warned = false;
            }
        }
    }

    /**
     * Whether a firewall call failed since the last full resync, so the kernel sets may lack a stored ban or hold a
     * lifted one; guarded by this object's monitor, where every mutation runs.
     */
    private boolean kernelBehind;

    /**
     * The stored bans the last resync left out of the kernel, by id, because their address is protected by now, and
     * which protections it went by; both guarded by this object's monitor.
     */
    private Set<Integer> spared = Set.of();
    private @Nullable Object protections;

    /** The production shape: the real clock, operator alerts and the background ban writer. */
    BanService(@NonNull NftService nft) {
        this(nft, Now::millis, SecurityNotifier.ALERTS, backgroundWriter(), BanService::otherServersSawASignIn,
            (banId, address, scope, alone, at) -> SharedLifts.INSTANCE.lifted(banId, address, scope, alone, at),
            AddressUses.PUBLISHED);
    }

    /** What the kernel dropped of banned addresses since this program first read it, under this object's monitor. */
    private @Nullable StoppedPackets dropped;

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
        this(nft, clock, notifier, writer, (address, house) -> false, (banId, address, scope, alone, at) -> { });
    }

    /** Test constructor: nothing is known of who comes through an address. */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock, @NonNull SecurityNotifier notifier,
               @NonNull Executor writer, @NonNull SignInsElsewhere signedInElsewhere, @NonNull LiftSink lifts) {
        this(nft, clock, notifier, writer, signedInElsewhere, lifts, AddressUses.UNKNOWN);
    }

    /**
     * @param writer where automatic bans and cache loads run; {@code Runnable::run} makes them
     *               synchronous, which is what a test asserting on the row right after wants
     * @param lifts told of each lift, after its commit and under this object's monitor, so it may not wait for anything
     */
    BanService(@NonNull NftService nft, @NonNull LongSupplier clock, @NonNull SecurityNotifier notifier,
               @NonNull Executor writer, @NonNull SignInsElsewhere signedInElsewhere, @NonNull LiftSink lifts,
               @NonNull AddressUses uses) {
        this.nft = nft;
        this.clock = clock;
        this.notifier = notifier;
        this.writer = writer;
        this.signedInElsewhere = signedInElsewhere;
        this.lifts = lifts;
        this.uses = uses;
    }

    /**
     * @return whether the shared reputation tells of a sign-in from the address; false while the spam service does not
     *         answer, which changes nothing
     */
    private static boolean otherServersSawASignIn(@NonNull String address, boolean ofTheHouse) {
        SpamserviceClient client = SpamserviceConnection.get().client();
        Reputation reputation = client == null ? null : client.reputation(address);
        return reputation != null && (counted(reputation, VOUCH_CATEGORY)
            || !ofTheHouse && counted(reputation, SIGN_IN_CATEGORY));
    }

    private static boolean counted(@NonNull Reputation reputation, @NonNull String category) {
        Reputation.CategoryEvents events = reputation.positiveCategory(category);
        return events != null && events.count() > 0;
    }

    /** The shared reputation's category of {@link SecurityEventTypes#AUTH_LOGIN_SUCCEEDED}, what stands before its dot. */
    private static final String VOUCH_CATEGORY = FailedLogins.VOUCHED.substring(0, FailedLogins.VOUCHED.indexOf('.'));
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
     * Switched off, what an earlier process left in the kernel goes.
     */
    public void boot() {
        refreshCache();
        if (!nft.isEnabled()) {
            leaveKernel();
        }
        if (nft.isEnabled() && this.nftBootStarted.compareAndSet(false, true)) {
            // Its own daemon lane, named exactly "nft-resync": a sudo nft call can be slow, and nothing waits for it.
            this.nftBoot = JobRunner.createDaemonSerial("nft-resync").runAsync(() ->
                ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.NFT_RESYNC, () -> {
                    Blast.log("NFT: background boot reconciliation started");
                    programKernel();
                    Blast.log("NFT: background boot reconciliation finished");
                })).whenComplete((done, failure) -> {
                    if (failure != null) {
                        Blast.log("NFT: background boot reconciliation failed -", failure);
                    }
                });
        }
    }

    /**
     * Takes what an earlier process left in the kernel out of it, in the background, on a server that enforces no bans:
     * the table outlives the process, and its rules would go on dropping addresses nobody can lift here.
     */
    void leaveKernel() {
        // Without the helper there is no way to root here, and so nothing an installed server left.
        if (Files.exists(Path.of(PrivilegedHelper.PATH))) {
            inBackground("nft-leave", this.nft::takeDown, "NFT: the ban table of before could not be taken down -");
        }
    }

    /**
     * Runs one piece of firewall work as the system on a daemon lane of its own, which nothing waits for.
     *
     * @param failed what the log says before the failure of work that threw
     */
    static void inBackground(@NonNull String lane, @NonNull Runnable work, @NonNull String failed) {
        JobRunner.createDaemonSerial(lane).runAsync(() -> ExecutionIdentity.runDetachedAsSystem(
            HohenheimSystemPurposes.NFT_RESYNC, work)).whenComplete((done, failure) -> {
                if (failure != null) {
                    Blast.log(failed, failure);
                }
            });
    }

    /**
     * Fetches the delivery networks' addresses where those in use are a day old and this server's firewall drops what it
     * bans; may take seconds.
     *
     * @return whether other addresses are known now
     */
    public static boolean refreshDeliveryNetworks() {
        return HohenheimSettings.isOn(HohenheimSettings.Security.NFTABLES_ENABLED)
            && HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED) && AddressUses.NETWORKS.refresh();
    }

    /**
     * Puts every rule and stored ban in the kernel, the protected addresses known first: names are resolved here.
     *
     * AIDEV-NOTE: a ban over everything of a delivery network's server never comes into the kernel, going by the list
     * already here; only then is a newer one fetched, since what an earlier process left there may be what stops it.
     */
    private void programKernel() {
        ProtectedVisitors.resolveNames();
        AddressUses.NETWORKS.readKept();
        this.nft.setup(NftService.configuredPorts(), NftService.configuredSshPorts());
        this.narrowKnown(true);
        this.resyncNftables();
        if (refreshDeliveryNetworks()) {
            this.narrowKnown(false);
        }
    }

    /**
     * Follows the switches of bans and of the firewall at runtime: on, the kernel gets every rule and stored ban; off,
     * nothing of them is left in it.
     *
     * AIDEV-NOTE: what is off must refuse nobody at once. The kernel keeps a table until it is deleted, past a restart
     * of this server too, and whoever switches this off may be the one a ban over everything keeps out.
     */
    void enforcementChanged() {
        if (this.nft.isEnabled()) {
            this.programKernel();
        } else {
            this.nft.takeDown();
        }
    }

    /**
     * Puts the drop rules' ports in force again, after a port they cover moved at runtime (SFTP switched on or off,
     * NftService.configuredSshPorts); the banned sets are kept. Never throws, as every nft step here.
     */
    public void portsChanged() {
        if (nft.isEnabled()) {
            nft.setup(NftService.configuredPorts(), NftService.configuredSshPorts());
            CountryGate.INSTANCE.enforce();
        }
    }

    // -----------------------------------------------------------------------
    // Hot path
    // -----------------------------------------------------------------------

    /**
     * O(1) check against the cached active-ban set (app-level enforcement
     * only): v4 addresses match exactly, v6 addresses match their /64 key or their own.
     *
     * @return whether a ban of the sites or of everything refuses the address, or it is a listed network's
     *         ({@link ListedNetworks}) or a refused country's ({@link CountryGate}), which have no ban
     */
    public boolean isBanned(@NonNull String ip) {
        return this.refuses(ip, Refused::sites) || ListedNetworks.INSTANCE.refuses(ip)
            || CountryGate.INSTANCE.refuses(ip);
    }

    /** @return {@link #isBanned} but for a ban of the sites alone, for traffic no narrower ban refuses */
    public boolean isBannedFromEverything(@NonNull String ip) {
        return this.refuses(ip, Refused::everything) || ListedNetworks.INSTANCE.refuses(ip)
            || CountryGate.INSTANCE.refuses(ip);
    }

    /**
     * Whether a ban of SSH refuses the address: the kernel keeps it from the SSH ports, so this is for SSH that comes
     * in by another one. Reads the bans, which {@link #isBanned}'s hot path never does for SSH.
     */
    public boolean isBannedFromSsh(@NonNull String ip) {
        return HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED) && !ProtectedVisitors.protects(ip)
            && blockingNow(ip).stream().anyMatch(ban -> covers(ban, BanScope.SSH));
    }

    /** AIDEV-NOTE: the protections are asked only of an address with a ban: one protected after it is free at once. */
    private boolean refuses(@NonNull String ip, @NonNull Function<Refused, @Nullable Long> until) {
        if (!HohenheimSettings.isOn(HohenheimSettings.Security.BANS_ENABLED)) {
            return false;
        }
        Map<String, Refused> bans = this.currentCache();
        if (bans == null) {
            // Boot warms the cache; this is the early-datasource (or swapped-datasource) retry, and it
            // never runs the query on the caller's (I/O) thread.
            queueCacheLoad();
            return false;
        }
        // Both of an IPv6 address: whether its /64 is shared with a server of ours may have changed since the ban.
        return (refuses(bans.get(ip.indexOf(':') >= 0 ? String.valueOf(IpLiterals.subnetKey(ip)) : ip), until)
            || ip.indexOf(':') >= 0 && refuses(bans.get(exactly(ip)), until)) && !ProtectedVisitors.protects(ip);
    }

    private static boolean refuses(@Nullable Refused refused, @NonNull Function<Refused, @Nullable Long> until) {
        return refused != null && stillBanned(until.apply(refused));
    }

    /** @return an address alone in the one spelling a ban of it is stored in; text that is none as given */
    private static @NonNull String exactly(@NonNull String ip) {
        byte[] address = IpLiterals.parse(ip);
        return address == null ? ip : IpRanges.format(address);
    }

    private static boolean stillBanned(@Nullable Long until) {
        return until != null && until > Now.millis();
    }

    // -----------------------------------------------------------------------
    // Mutations
    // -----------------------------------------------------------------------

    /** Tells what the kernel dropped of banned addresses since the last reading; a server that bans nobody has none. */
    public void countDropped() {
        // Read outside the monitor: a ban must not wait for the kernel's answer.
        Map<String, Long> readings = this.nft.isEnabled() ? this.nft.packetsOfBanned() : null;
        if (readings == null) {
            return;
        }
        long more;
        synchronized (this) {
            StoppedPackets before = this.dropped;
            this.dropped = StoppedPackets.after(before, readings);
            more = before == null ? 0 : this.dropped.packets() - before.packets();
        }
        StoppedVisitors.inKernel(StoppedVisitors.BANNED, more);
    }

    /**
     * Automatic-ban entry point of what THIS server saw (threat scorer): create a ban that lasts as {@link BanLadder}
     * says, for the caller's reason, as wide as {@link BanLadder#sentenceOf} says. Idempotent
     * for an actor a ban as wide refuses already, a no-op when bans are disabled, and subject
     * to the global {@code security.auto_ban_budget_per_hour} budget: the visitor may be one a rule of ours is wrong
     * about.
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
        this.queueAutoBan(ip, eventType, BanScope.forEventType(eventType), suspect, OWN_EVIDENCE, reason);
    }

    /**
     * {@link #autoBan} of an address that did nothing here but attack ({@link AnsweredVisitors#onlyAttacked}), which
     * no budget holds back: many attackers at once are no fault of ours.
     */
    void attackerBan(@NonNull String ip, @NonNull String eventType, @NonNull String reason) {
        this.queueAutoBan(ip, eventType, BanScope.forEventType(eventType), BanLadder.Suspect.PROGRAM, ONLY_ATTACKED,
            reason);
    }

    /**
     * {@link #autoBan} over what the shared database holds ({@link ReputationBanPolicy}), this server's own reports
     * included.
     *
     * AIDEV-NOTE: a person's lift takes this server's own reports back ({@link SharedLifts}) but no other server's, so
     * it holds these bans off for as long as the reports of before the lift still count; a day would let another
     * server's verdict ban the lifted address again.
     *
     * @param seenAt  where what was reported was seen: all a ban refuses that a person may have earned
     * @param reports what the shared database said of the reports
     */
    void reputationBan(@NonNull String ip, @NonNull BanScope seenAt, BanLadder.@NonNull Suspect suspect,
                       @NonNull Reports reports, @NonNull String reason) {
        this.queueAutoBan(ip, REPUTATION, seenAt, suspect, reports, reason);
    }

    /**
     * The ban or the pause an address earned by logins that failed at this server's SSH or SFTP ({@link LoginTries}).
     * A sign-in from it within 30 days at any server's panel, SSH or SFTP spares it, one at a site does not: anybody may
     * make an account at some of those. No budget holds it back, since a rule with
     * so few tries bans hundreds a day and holds nobody who only visits.
     *
     * @param whole whether it is refused everything, as a program is; else SSH and SFTP are closed for an hour
     */
    void loginBan(@NonNull String ip, @NonNull String eventType, boolean whole, @NonNull String reason) {
        this.queueAutoBan(ip, eventType, BanScope.SSH,
            whole ? BanLadder.Suspect.PROGRAM : BanLadder.Suspect.PERHAPS_A_PERSON,
            whole ? FAILED_LOGINS : FAILED_LOGIN, reason);
    }

    /**
     * What a ban is made over.
     *
     * @param counted over how long the shared database counts it, zero for what this server saw itself
     * @param newest  when the last of it was seen, null for just now or not told
     * @param kind    what it is, for whom it spares and what holds it back
     */
    record Reports(@NonNull Duration counted, @Nullable Instant newest, @NonNull Kind kind) {

        /** What is known of the evidence beside who may be behind it. */
        enum Kind {

            /** Seen here, or reported by others. */
            SEEN,

            /** The address was established to do nothing here but attack ({@link #attackerBan}). */
            ONLY_ATTACKED,

            /** Added up over days and servers ({@link #keptBan}). */
            KEPT,

            /** Failed logins here that earned a whole ban ({@link #loginBan}). */
            FAILED_LOGINS,

            /** One login nobody of the house makes, here or at another server: a pause of the ladder's first length. */
            ONE_UNKNOWN_NAME,

            /** One secret file asked of a site, here or at another server: the sites close for that same pause. */
            ONE_SECRET_FILE,

            /** Secret files asked for again within the days they count ({@link SiteProbes}). */
            SECRET_FILES
        }

        Reports(@NonNull Duration counted, @Nullable Instant newest) {
            this(counted, newest, Kind.SEEN);
        }

        /** @return whether any sign-in from the address spares it, a site's too, whatever a program would do */
        private boolean sparesWhoSignedIn() {
            return switch (this.kind) {
                case KEPT, ONE_SECRET_FILE, SECRET_FILES -> true;
                case SEEN, FAILED_LOGINS, ONE_UNKNOWN_NAME, ONLY_ATTACKED -> false;
            };
        }

        /** @return whether it is over logins at SSH or SFTP, which only somebody the house gave an account is spared */
        private boolean isOverLogins(@Nullable String eventType, @NonNull BanScope seenAt) {
            return switch (this.kind) {
                case FAILED_LOGINS, ONE_UNKNOWN_NAME -> true;
                // Another server's word on its SSH may be over a few failed logins.
                case KEPT, SEEN -> REPUTATION.equals(eventType) && seenAt == BanScope.SSH;
                case ONE_SECRET_FILE, SECRET_FILES, ONLY_ATTACKED -> false;
            };
        }

        private boolean isPause() {
            return this.kind == Kind.ONE_UNKNOWN_NAME || this.kind == Kind.ONE_SECRET_FILE;
        }

        /** @return whether it bans only an address known to be one visitor's */
        private boolean needsOneVisitor() {
            return this.kind == Kind.ONE_SECRET_FILE || this.kind == Kind.SECRET_FILES;
        }

        /** @return how long a person's lift holds a ban over it off */
        private @NonNull Duration heldOffByALift() {
            return this.counted.compareTo(LIFT_HOLDS) > 0 ? this.counted : LIFT_HOLDS;
        }
    }

    private static final Reports OWN_EVIDENCE = new Reports(Duration.ZERO, null);
    private static final Reports ONLY_ATTACKED = new Reports(Duration.ZERO, null, Reports.Kind.ONLY_ATTACKED);

    /** A person's lift holds these off for as long as the tries of before it count. */
    private static final Reports FAILED_LOGINS = new Reports(Duration.ofDays(FailedLogins.DAYS), null,
        Reports.Kind.FAILED_LOGINS);
    private static final Reports FAILED_LOGIN = new Reports(Duration.ofDays(FailedLogins.DAYS), null,
        Reports.Kind.ONE_UNKNOWN_NAME);

    /** @return the budget a ban spends, null for one no budget holds back */
    private @Nullable HourlyBudget budgetOf(@Nullable String eventType, @NonNull Reports reports) {
        if (REPUTATION.equals(eventType)) {
            return this.shared;
        }
        return switch (reports.kind()) {
            case ONLY_ATTACKED, FAILED_LOGINS, ONE_UNKNOWN_NAME, ONE_SECRET_FILE, SECRET_FILES -> null;
            case SEEN, KEPT -> this.own;
        };
    }

    /**
     * {@link #reputationBan} over one server's verdict, for an address that never came here ({@link SharedVerdicts});
     * done when this returns.
     *
     * AIDEV-NOTE: a firewall that refuses it leaves the stored ban standing for the sweep to program, where an automatic
     * ban over a visitor is rolled back: that visitor keeps scoring and is banned again, this one is told of once.
     *
     * @param seenAt where the other server saw what earned it; the ban is over everything wherever that was, but
     *               for an address many people come through
     * @return false when the hour's budget for such bans is spent, so this one is still to be made
     */
    boolean verdictBan(@NonNull String ip, @NonNull BanScope seenAt, @NonNull Reports reports, @NonNull String reason) {
        return this.reportedBan(ip, seenAt, BanLadder.Suspect.PROGRAM, reports, reason);
    }

    private boolean reportedBan(@NonNull String ip, @NonNull BanScope seenAt, BanLadder.@NonNull Suspect suspect,
                                @NonNull Reports reports, @NonNull String reason) {
        String problem = protectionProblem(ip);
        if (problem != null) {
            logRefusalThrottled(ip, problem);
            return true;
        }
        return writeAutoBan(ip, bannableTarget(ip), REPUTATION, seenAt, suspect, reports, reason, false);
    }

    /**
     * {@link #verdictBan} over what an address kept doing at all our servers together.
     *
     * AIDEV-NOTE: nobody saw a program at work here, only many tries, so every doubt spares the address: a sign-in
     * anywhere, a site's too unless the tries were at SSH, a delivery network's server, and one nobody can say of whether a crowd shares it.
     *
     * @return false when it is still to be made: the hour's budget is spent, or who comes through is not known now
     */
    boolean keptBan(@NonNull String ip, @NonNull BanScope seenAt, @NonNull Reports reports, @NonNull String reason) {
        return this.verdictBan(ip, seenAt, new Reports(reports.counted(), reports.newest(), Reports.Kind.KEPT), reason);
    }

    /**
     * Closes SSH and SFTP over one login another server saw that nobody of the house makes ({@link FailedLogins#NOBODYS}),
     * for what is left of the pause since.
     *
     * @return as {@link #verdictBan}
     */
    boolean pause(@NonNull String ip, @NonNull Reports reports, @NonNull String reason) {
        return reports.newest() != null && BanLadder.isPauseOver(reports.newest())
            || this.reportedBan(ip, BanScope.SSH, BanLadder.Suspect.PERHAPS_A_PERSON,
                new Reports(reports.counted(), reports.newest(), Reports.Kind.ONE_UNKNOWN_NAME), reason);
    }

    /**
     * What an address earned by asking a site here for a secret file ({@link SiteProbes}): the sites close for an hour,
     * and whoever asks again after that hour within the days it counts is refused everything.
     *
     * AIDEV-NOTE: the stored pause is the memory of the first question. One asked while the pause is still being made,
     * or before it ended, came with the first and adds nothing here; three probes ban by their points.
     */
    void secretFileAsked(@NonNull String ip) {
        String normalized = normalizeBanTarget(ip);
        if (normalized == null) {
            return;
        }
        try {
            this.writer.execute(() -> this.judgeSecretFile(ip, normalized));
        } catch (RejectedExecutionException full) {
            noteDroppedAutoBan(normalized);
        }
    }

    private void judgeSecretFile(@NonNull String ip, @NonNull String normalized) {
        Instant now = Now.instant();
        List<Row> pauses = Models.get(BanModel.class).find().noCache().where(BanModel.IP.eq(normalized))
            .where(BanModel.EVENT_TYPE.eq(SiteProbes.SECRET_FILE)).where(BanModel.LIFTED_AT.isNull())
            .where(BanModel.CREATED_AT.gt(now.minus(SECRET_FILES_COUNT))).all();
        if (pauses.stream().noneMatch(pause -> pause.get(BanModel.EXPIRES_AT).isAfter(now))) {
            boolean again = !pauses.isEmpty();
            this.queueAutoBan(ip, SiteProbes.SECRET_FILE, BanScope.WEB,
                again ? BanLadder.Suspect.PROGRAM : BanLadder.Suspect.PERHAPS_A_PERSON,
                new Reports(SECRET_FILES_COUNT, null, again ? Reports.Kind.SECRET_FILES : Reports.Kind.ONE_SECRET_FILE),
                HohenheimViolations.textOf(HohenheimSecurity.causeOf(SiteProbes.SECRET_FILE, again ? 2 : 1)));
        }
    }

    private static final Duration SECRET_FILES_COUNT = Duration.ofDays(SiteProbes.DAYS);

    /**
     * {@link #secretFileAsked} over what the spam service added up of every server.
     *
     * @param again whether it is refused everything; else the sites close for what is left of the hour since
     * @return as {@link #verdictBan}
     */
    boolean secretFilesBan(@NonNull String ip, boolean again, @NonNull Reports reports, @NonNull String reason) {
        return !again && reports.newest() != null && BanLadder.isPauseOver(reports.newest())
            || this.reportedBan(ip, BanScope.WEB,
                again ? BanLadder.Suspect.PROGRAM : BanLadder.Suspect.PERHAPS_A_PERSON, new Reports(reports.counted(),
                    reports.newest(), again ? Reports.Kind.SECRET_FILES : Reports.Kind.ONE_SECRET_FILE), reason);
    }

    /** @return which of the addresses are banned from everything now, as a ban stores them, in one read */
    @NonNull Set<String> heldAmong(@NonNull List<String> addresses) {
        List<String> keys = addresses.stream().map(BanService::normalizeBanTarget).filter(Objects::nonNull).distinct()
            .toList();
        Set<String> held = new HashSet<>();
        if (!keys.isEmpty()) {
            for (Row row : Models.get(BanModel.class).find().noCache().where(BanModel.IP.in(keys))
                    .where(BanModel.ACTIVE.eq(true)).all()) {
                if (covers(row, BanScope.EVERYTHING) && BanModel.blockedNow(row, Now.instant())) {
                    held.add(row.get(BanModel.IP));
                }
            }
        }
        return held;
    }

    private void queueAutoBan(@NonNull String ip, @Nullable String eventType, @NonNull BanScope seenAt,
                              BanLadder.@NonNull Suspect suspect, @NonNull Reports reports,
                              @NonNull String reason) {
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
        String queueKey = suspect.token() + " " + seenAt.token() + " " + normalized;
        if (!this.queuedAutoBans.add(queueKey)) {
            return;   // this actor's ban in this scope is already on its way
        }
        try {
            this.writer.execute(() -> {
                try {
                    writeAutoBan(ip, normalized, eventType, seenAt, suspect, reports, reason, true);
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

    /**
     * The writer half of {@link #autoBan}: dedupe per scope, spend the budget, create the row.
     *
     * AIDEV-NOTE: how wide the ban is says who is behind it; whether a person's lift holds it off and which time it is
     * go by the place it was seen at, so a lift about the sites never excuses an attack on SSH.
     *
     * @param rollbackOnNftFailure whether a ban the firewall refuses is forgotten again
     * @return false when the budget is spent, so nothing was decided about the address
     */
    private boolean writeAutoBan(@NonNull String ip, @NonNull String normalized,
                              @Nullable String eventType, @NonNull BanScope seenAt,
                              BanLadder.@NonNull Suspect suspect, @NonNull Reports reports,
                              @NonNull String reason, boolean rollbackOnNftFailure) {
        Duration liftHolds = reports.heldOffByALift();
        BanModel bans = Models.get(BanModel.class);
        HourlyBudget hour = budgetOf(eventType, reports);
        if (findActiveBan(bans, normalized, BanScope.EVERYTHING) != null) {
            return true;
        }
        // Outside the monitor: another server may be asked, and an administrator's ban must not wait for its answer.
        AddressUse use = this.uses.ask(addressOf(normalized));
        if (reports.kind() == Reports.Kind.KEPT && (use == null || use == AddressUse.DELIVERY_NETWORK)) {
            return use != null;
        }
        if (reports.needsOneVisitor() && use != AddressUse.ONE_VISITOR) {
            // One stranger's question may not close every site to a crowd; three probes still ban it as they did.
            return use != null || !this.uses.isConnected();
        }
        if (reports.kind() == Reports.Kind.FAILED_LOGINS && use == null && this.uses.isConnected()) {
            // The spam service is there and says nothing now: neither whether a crowd comes through the address nor
            // whether somebody signed in at another server. SSH closes for an hour, and the next try asks again.
            return writeAutoBan(ip, normalized, eventType, seenAt, BanLadder.Suspect.PERHAPS_A_PERSON, FAILED_LOGIN,
                reason, rollbackOnNftFailure);
        }
        // AIDEV-NOTE: who comes through the address is not said yet, and somebody will say: the ban closes the place it
        // was seen at alone until then ({@link #learnUses} widens it over one visitor). Until 2027-01-01 a server just
        // started, its spam service not reached yet, shut a VPN's exit out of everything until the next sweep.
        boolean untold = use == null && this.uses.isConnected();
        if (findActiveBan(bans, normalized,
                verdictOn(bans, normalized, eventType, seenAt, suspect, use, untold, reports).scope()) != null) {
            return true;
        }
        String known = reports.isOverLogins(eventType, seenAt) ? whoOfTheHouseIsAt(normalized)
            : whoIsKnownAt(normalized, reports.sparesWhoSignedIn() ? BanLadder.Suspect.PERHAPS_A_PERSON : suspect);
        if (known != null) {
            logRefusalThrottled(ip, known);
            return true;
        }
        int exhaustedBudget = 0;
        boolean banned = false;
        boolean room = true;
        synchronized (this) {
            // AIDEV-NOTE: the dedupe asks for a ban at least as wide. It used to find any active row for the
            // address, so a web ban silently suppressed the SSH ban for the same actor's brute force (and
            // vice versa) -- the kernel set for the other scope never got the element.
            Verdict verdict = verdictOn(bans, normalized, eventType, seenAt, suspect, use, untold, reports);
            if (findActiveBan(bans, normalized, verdict.scope()) != null) {
                return true;
            }
            if (isLiftedWithin(liftHolds, bans, normalized, seenAt)) {
                logRefusalThrottled(ip, "a person lifted its last ban within the last " + liftHolds.toHours() + " h");
                return true;
            }

            Duration length = lengthLeft(bans, normalized, verdict, reports);
            if (length == null) {
                return true;
            }

            long now = this.clock.getAsLong();
            int budget = hour == null ? 0 : hour.allowed();
            if (hour != null) {
                hour.prune(now);
            }
            if (hour != null && hour.made.size() >= budget) {
                room = false;
                hour.suppressed++;
                if (!hour.warned) {
                    hour.warned = true;
                    exhaustedBudget = budget;
                    Blast.slog("security." + hour.name + "_budget_exceeded", Map.of("budget", budget));
                    Blast.log("BANS: the budget", hour.name, "of", budget,
                        "per sliding hour EXHAUSTED; further automatic bans are SUPPRESSED"
                            + " (possible trigger runaway or event poisoning)");
                }
            } else {
                try {
                    String why = whyShort(reasonOf(reason, verdict.time()), use);
                    createBanNormalized(bans, normalized, why, BanModel.SOURCE_AUTO, eventType, verdict.scope(), length, verdict, rollbackOnNftFailure);
                    if (hour != null) {
                        hour.made.addLast(now);
                    }
                    banned = true;
                    if (!REPUTATION.equals(eventType)) {
                        StoppedVisitors.banned(addressOf(normalized), why, length);
                    }
                } catch (RuntimeException e) {
                    if (!rollbackOnNftFailure) {
                        throw e;
                    }
                    Blast.log("BANS: auto-ban failed for", ip, "-", e.getMessage());
                }
            }
        }
        if (hour != null && exhaustedBudget > 0) {
            notifyBudgetExhausted(hour.name, exhaustedBudget);
        }
        if (banned) {
            tellOtherServers(normalized, eventType, suspect);
        }
        return room;
    }

    /**
     * @return why the people known at an address spare it this ban, null when none do; may ask another server, which it
     *         does only where its answer can matter: a sign-in at a site spares nobody what only a program does
     */
    private @Nullable String whoIsKnownAt(@NonNull String normalized, BanLadder.@NonNull Suspect suspect) {
        Microcopy known = ProtectedVisitors.knownRefusal(normalized, suspect);
        if (known == null && suspect == BanLadder.Suspect.PERHAPS_A_PERSON
                && this.signedInElsewhere.saw(addressOf(normalized), false)) {
            known = ProtectedVisitors.KNOWN_ELSEWHERE;
        }
        return known == null ? null : HohenheimViolations.textOf(known);
    }

    /** {@link #whoIsKnownAt} for a ban over logins at SSH or SFTP: a sign-in at a site says nothing there. */
    private @Nullable String whoOfTheHouseIsAt(@NonNull String normalized) {
        Microcopy known = ProtectedVisitors.houseRefusal(normalized);
        if (known == null && this.signedInElsewhere.saw(addressOf(normalized), true)) {
            known = ProtectedVisitors.KNOWN_ELSEWHERE;
        }
        return known == null ? null : HohenheimViolations.textOf(known);
    }

    /**
     * Reports a ban over what only a program does as one event of its own, so the servers sharing the reputation ban
     * the address before it comes there ({@link SharedVerdicts}).
     *
     * AIDEV-NOTE: the event type says where it was earned ({@link BanScope#verdictTypeOver}): the others ban over either
     * from everything, one from before that ban in that place alone. A ban another server's evidence made is never
     * reported: two servers would keep each other's bans alive. A person's lift takes the event back
     * ({@link SharedLifts}).
     */
    private static void tellOtherServers(@NonNull String normalized, @Nullable String eventType,
                                         BanLadder.@NonNull Suspect suspect) {
        if (suspect == BanLadder.Suspect.PROGRAM && eventType != null
                && !REPUTATION.equals(eventType)) {
            SecurityEvents.report(BanScope.verdictTypeOver(eventType), addressOf(normalized),
                Map.of(SharedReports.EVIDENCE_DETAIL, eventType));
        }
    }

    /** @return the address a ban's key names: itself, or the first of an IPv6 /64 */
    static @NonNull String addressOf(@NonNull String normalized) {
        int prefix = normalized.indexOf('/');
        return prefix < 0 ? normalized : normalized.substring(0, prefix);
    }

    /**
     * What an automatic ban made now would be, and what that was decided from.
     *
     * @param use  who comes through the address, null where that is not known
     * @param time which ban of the address this is, 1 for the first that counts
     */
    private record Verdict(@Nullable AddressUse use, BanLadder.@NonNull Suspect suspect, @NonNull BanScope seenAt,
                           int step, int time,
                           BanLadder.@NonNull Sentence sentence) {

        private @NonNull BanScope scope() {
            return this.sentence.scope();
        }
    }

    /** @param untold whether somebody will still say who comes through the address, so it is refused one place for now */
    private static @NonNull Verdict verdictOn(@NonNull BanModel bans, @NonNull String normalized,
                                              @Nullable String eventType, @NonNull BanScope seenAt,
                                              BanLadder.@NonNull Suspect suspect, @Nullable AddressUse use,
                                              boolean untold, @NonNull Reports reports) {
        Earlier earlier = earlierBans(bans, normalized, seenAt);
        int step = reports.isPause() ? BanLadder.PAUSE : BanLadder.isShared(use)
            ? BanLadder.sharedStep(!endedAt(bans, normalized, seenAt, Integer.MAX_VALUE).isEmpty())
            : REPUTATION.equals(eventType) ? BanLadder.reportedStep(suspect)
            : BanLadder.stepOf(suspect, earlier.step(), earlier.count());
        BanLadder.Sentence sentence = BanLadder.sentenceOf(use, suspect, seenAt, step);
        return new Verdict(use, suspect, seenAt, step, earlier.count() + 1,
            untold ? new BanLadder.Sentence(seenAt, sentence.length()) : sentence);
    }

    /**
     * @param before only bans made before the one of this id count
     * @return when each automatic ban of the address over what was seen in one place ends or ended, over other servers'
     *         reports too, those a person lifted and those of over a year ago left out
     */
    private static @NonNull List<Instant> endedAt(@NonNull BanModel bans, @NonNull String normalized,
                                                  @NonNull BanScope seenAt, int before) {
        return bans.find().where(BanModel.IP.eq(normalized)).where(BanModel.SOURCE.eq(BanModel.SOURCE_AUTO))
            .where(BanModel.LIFTED_AT.isNull()).where(BanModel.ID.lt(before))
            .where(BanModel.EXPIRES_AT.gt(Now.instant().minus(BanLadder.REMEMBERED))).all().stream()
            .filter(ban -> placeOf(ban) == seenAt).map(ban -> ban.get(BanModel.EXPIRES_AT)).toList();
    }

    /** @return where what earned an automatic ban was seen */
    private static @NonNull BanScope placeOf(@NonNull Row ban) {
        BanScope stored = BanScope.fromToken(ban.get(BanModel.SEEN_AT));
        BanScope scope = BanScope.fromToken(ban.get(BanModel.SCOPE));
        return ban.get(BanModel.SEEN_AT) != null && stored != null ? stored
            : scope == null || scope == BanScope.EVERYTHING ? BanScope.forEventType(ban.get(BanModel.EVENT_TYPE)) : scope;
    }

    /**
     * How long a ban made now lasts.
     *
     * AIDEV-NOTE: the shared database counts a report for days, so an address many people come through would be banned
     * again at every visit over what somebody else did there. A report from before its last ban ended was answered by
     * that ban, and a newer one bans from the moment it was seen, not from the visit of whoever comes next. A pause
     * over what another server saw runs from then too.
     *
     * @return null when nothing is left to ban over
     */
    private static @Nullable Duration lengthLeft(@NonNull BanModel bans, @NonNull String normalized,
                                                 @NonNull Verdict verdict, @NonNull Reports reports) {
        Duration length = verdict.sentence().length();
        Instant newest = reports.newest();
        if (newest == null || !BanLadder.isShared(verdict.use()) && !reports.isPause()) {
            return length;
        }
        if (endedAt(bans, normalized, verdict.seenAt(), Integer.MAX_VALUE).stream().anyMatch(end -> !end.isBefore(newest))) {
            return null;
        }
        Duration left = length.minus(Duration.between(newest, Now.instant()));
        return left.compareTo(length) > 0 ? length : left.isPositive() ? left : null;
    }

    /** @return the reason of a ban, with why it is short and narrow where many people come through the address */
    private static @NonNull String whyShort(@NonNull String reason, @Nullable AddressUse use) {
        return switch (use) {
            case null -> reason;
            case ONE_VISITOR -> reason;
            case SHARED_EXIT -> HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of("shared_exit")
                .withArg("cause", reason));
            case DELIVERY_NETWORK -> HohenheimViolations.textOf(HohenheimMicrocopy.BAN_CAUSE.of("delivery_network")
                .withArg("cause", reason));
        };
    }

    /** How many addresses one sweep asks the spam service about; the rest follow with the next. */
    private static final int MOST_ASKED = 500;

    /**
     * Narrows the bans in force of addresses this server itself knows many people come through.
     *
     * @param resyncFollows whether the kernel gets every stored ban anew right after, so no element is touched here
     */
    private synchronized void narrowKnown(boolean resyncFollows) {
        for (Row ban : this.listActive()) {
            this.learnUse(ban, this.uses.known(addressOf(ban.get(BanModel.IP))), resyncFollows);
        }
    }

    /**
     * Finds out who comes through the addresses with an automatic ban that did not say yet, and shortens and narrows the
     * bans of those many people come through. Called by the security sweep; asks the spam service outside the monitor.
     */
    public void learnUses() {
        int asked = 0;
        boolean answers = true;
        for (Row ban : this.listActive()) {
            if (!BanModel.SOURCE_AUTO.equals(ban.get(BanModel.SOURCE))) {
                continue;
            }
            String address = addressOf(ban.get(BanModel.IP));
            AddressUse use = this.uses.known(address);
            if (use == null && ban.get(BanModel.USED_BY) == null && answers && asked < MOST_ASKED) {
                asked++;
                use = this.uses.ask(address);
                // No answer, or a service from before it told: the next sweep asks again.
                answers = use != null;
            }
            this.learnUse(ban, use, false);
        }
    }

    /** @param resyncFollows whether the kernel gets every stored ban anew right after, so no element is touched here */
    private synchronized void learnUse(@NonNull Row ban, @Nullable AddressUse use, boolean resyncFollows) {
        if (use == null || !BanModel.SOURCE_AUTO.equals(ban.get(BanModel.SOURCE))
                || use.shared() == BanLadder.isShared(AddressUse.fromToken(ban.get(BanModel.USED_BY)))
                    && ban.get(BanModel.USED_BY) != null) {
            return;
        }
        BanModel bans = Models.get(BanModel.class);
        // A list's word only ever narrows: an address that left one keeps the short ban it has.
        if (!use.shared()) {
            if (ban.get(BanModel.USED_BY) == null) {
                bans.find().where(BanModel.ID.eq(ban.get(BanModel.ID))).assign(BanModel.USED_BY, use.token()).updateAll();
                // One visitor after all: what was held to one place until somebody said so becomes what it earned.
                if (BanLadder.Suspect.ofBan(ban.get(BanModel.SUSPECT)) == BanLadder.Suspect.PROGRAM
                        && scopeOf(ban) != BanScope.EVERYTHING) {
                    this.judge(ban, BanLadder.Suspect.PROGRAM, placeOf(ban), resyncFollows);
                }
            }
            return;
        }
        bans.find().where(BanModel.ID.eq(ban.get(BanModel.ID))).assign(BanModel.USED_BY, use.token())
            .assign(BanModel.REASON, truncate(whyShort(Objects.requireNonNullElse(ban.get(BanModel.REASON), ""), use), 255))
            .updateAll();
        this.judge(ban, BanLadder.Suspect.ofBan(ban.get(BanModel.SUSPECT)), placeOf(ban), resyncFollows);
    }

    /**
     * Decides an automatic ban in force again, over what is known of its address by now: its scope and its end, from
     * its making on, become what {@link BanLadder#sentenceOf} answers, and it runs out now where that end is past.
     * A ban by hand stands as the person made it.
     *
     * @param suspect who is behind it by now
     * @param seenAt  where what still earns it was seen
     */
    synchronized void judgeAgain(@NonNull Row ban, BanLadder.@NonNull Suspect suspect, @NonNull BanScope seenAt) {
        this.judge(ban, suspect, seenAt, false);
    }

    private void judge(@NonNull Row ban, BanLadder.@NonNull Suspect suspect, @NonNull BanScope seenAt,
                       boolean resyncFollows) {
        BanModel bans = Models.get(BanModel.class);
        Row stored = bans.find().where(BanModel.ID.eq(ban.get(BanModel.ID))).first();
        if (stored == null || !BanModel.SOURCE_AUTO.equals(stored.get(BanModel.SOURCE))
                || !BanModel.blockedNow(stored, Now.instant())) {
            return;
        }
        String ip = stored.get(BanModel.IP);
        AddressUse use = AddressUse.fromToken(stored.get(BanModel.USED_BY));
        int step = BanLadder.isShared(use)
            ? BanLadder.sharedStep(!endedAt(bans, ip, seenAt, stored.get(BanModel.ID)).isEmpty())
            : REPUTATION.equals(stored.get(BanModel.EVENT_TYPE))
                && !Objects.equals(stored.get(BanModel.STEP), BanLadder.PAUSE) ? BanLadder.reportedStep(suspect)
            : Objects.requireNonNullElse(stored.get(BanModel.STEP), 0);
        BanLadder.Sentence sentence = BanLadder.sentenceOf(use, suspect, seenAt, step);
        Instant now = Now.instant();
        Instant end = stored.get(BanModel.CREATED_AT).plus(sentence.length());
        boolean over = !end.isAfter(now);
        bans.find().where(BanModel.ID.eq(stored.get(BanModel.ID)))
            .assign(BanModel.SCOPE, sentence.scope().token())
            .assign(BanModel.SUSPECT, suspect.token())
            .assign(BanModel.SEEN_AT, seenAt.token())
            .assign(BanModel.STEP, step)
            .assign(BanModel.ACTIVE, !over)
            .assign(BanModel.EXPIRES_AT, over ? now : end)
            .updateAll();
        // The kernel keeps an element's first timeout, so the old one goes also where the scope stayed.
        BanScope before = scopeOf(stored);
        if (resyncFollows) {
            Blast.log("BANS: the ban of", ip, "is of an address many people come through");
        } else if (!over) {
            replaceElement(sentence.scope(), ip, Duration.between(now, end),
                before == null ? Set.of() : Set.of(before));
        } else if (before != null) {
            this.kernelBehind |= !nft.removeBan(before, ip);
        }
        // Another ban of the same scopes may have lost its element with this one's: the sweep puts it back.
        this.kernelBehind |= !blockingNow(ip).stream().allMatch(row -> row.get(BanModel.ID).equals(
            stored.get(BanModel.ID)));
        recache(ip);
        Blast.log("BANS: the ban of", ip, "was judged again:", over ? "over" : sentence.scope().token() + " until " + end);
    }

    /**
     * The automatic bans of an actor over what was seen in one place that still count against it.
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
     * A pause over failed logins is no earlier ban: a mistyped name now and then may not make the first ban a year.
     */
    private static @NonNull Earlier earlierBans(@NonNull BanModel bans, @NonNull String normalized,
                                                @NonNull BanScope seenAt) {
        int count = 0;
        int step = -1;
        for (Row row : bans.find().where(BanModel.IP.eq(normalized)).where(BanModel.SOURCE.eq(BanModel.SOURCE_AUTO))
                .where(BanModel.LIFTED_AT.isNull())
                .where(BanModel.EXPIRES_AT.gt(Now.instant().minus(BanLadder.REMEMBERED))).all()) {
            boolean paused = Objects.equals(row.get(BanModel.STEP), BanLadder.PAUSE)
                && (BanScope.isLoginTry(row.get(BanModel.EVENT_TYPE))
                    || SiteProbes.SECRET_FILE.equals(row.get(BanModel.EVENT_TYPE)));
            if (BanScope.forEventType(row.get(BanModel.EVENT_TYPE)) == seenAt
                    && !REPUTATION.equals(row.get(BanModel.EVENT_TYPE)) && !paused) {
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
     * @return whether this actor's newest ban at the place was lifted within {@code holds}; only a person lifts,
     *         and a ban a person made since is the newer one, which ends the hold
     */
    private static boolean isLiftedWithin(@NonNull Duration holds, @NonNull BanModel bans, @NonNull String normalized,
                                          @NonNull BanScope seenAt) {
        Row lifted = bans.find().where(BanModel.IP.eq(normalized))
            .where(BanModel.LIFTED_AT.gt(Now.instant().minus(holds)))
            .all().stream().filter(row -> covers(row, seenAt))
            .max(Comparator.comparingInt(row -> row.get(BanModel.ID))).orElse(null);
        return lifted != null && bans.find().where(BanModel.IP.eq(normalized))
            .where(BanModel.ID.gt(lifted.get(BanModel.ID))).all().stream()
            .noneMatch(row -> covers(row, seenAt));
    }

    /** @return whether a stored ban refuses all a ban of the scope would; a pre-scope row is WEB */
    private static boolean covers(@NonNull Row ban, @NonNull BanScope scope) {
        BanScope own = BanScope.fromToken(ban.get(BanModel.SCOPE));
        return own != null && own.covers(scope);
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
    public @NonNull AutoBanBudget autoBanBudget() {
        return this.stateOf(this.own);
    }

    /** @return {@link #autoBanBudget} of the bans over other servers' reports */
    public @NonNull AutoBanBudget sharedBanBudget() {
        return this.stateOf(this.shared);
    }

    private synchronized @NonNull AutoBanBudget stateOf(@NonNull HourlyBudget hour) {
        hour.prune(this.clock.getAsLong());
        return new AutoBanBudget(hour.allowed(), hour.made.size(), hour.suppressed);
    }

    private void notifyBudgetExhausted(@NonNull String name, int budget) {
        try {
            this.notifier.send(NotificationEvents.AUTO_BAN_BUDGET_EXHAUSTED,
                HohenheimMicrocopy.ALERT.of(name + "_budget_subject"),
                HohenheimMicrocopy.ALERT.of(name + "_budget_body").withArg("budget", budget));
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
     * existing active row when a ban at least as wide holds the IP already: a web ban never
     * stands in for an SSH one or the other way around, and each is lifted on its own.
     *
     * @throws IllegalArgumentException when the IP is unparseable or protected
     */
    public synchronized @NonNull Row createBan(@NonNull String ip, @Nullable String reason,
                                               @NonNull String source,
                                               @Nullable String eventType,
                                               @NonNull BanScope scope,
                                               @Nullable Duration ttl) {
        String normalized = this.bannableTarget(ip, scope);

        BanModel bans = Models.get(BanModel.class);
        Row existing = findActiveBan(bans, normalized, scope);
        if (existing != null) {
            return existing;
        }

        return createBanNormalized(bans, normalized, reason, source, eventType, scope, ttl, null, false);
    }

    /**
     * @return the key a ban of the address stores: v4 as given, v6 as {@link ProtectedVisitors#keyOf} says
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

    private @NonNull String bannableTarget(@NonNull String ip, @NonNull BanScope scope) {
        String target = bannableTarget(ip);
        if (scope == BanScope.EVERYTHING && this.uses.known(addressOf(target)) == AddressUse.DELIVERY_NETWORK) {
            throw new IllegalArgumentException(HohenheimViolations.textOf(EDGE_REFUSAL));
        }
        return target;
    }

    private static final Microcopy EDGE_REFUSAL = HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_edge");

    /** @return why a person may not ban the address in a scope, in words, null when that is fine */
    public @Nullable Microcopy refusalOf(@NonNull String ip, @NonNull BanScope scope) {
        Microcopy refusal = protection(ip);
        String key = refusal == null ? normalizeBanTarget(ip) : null;
        return key != null && scope == BanScope.EVERYTHING
            && this.uses.known(addressOf(key)) == AddressUse.DELIVERY_NETWORK ? EDGE_REFUSAL : refusal;
    }

    private @NonNull Row createBanNormalized(@NonNull BanModel bans, @NonNull String normalized,
                                             @Nullable String reason, @NonNull String source,
                                             @Nullable String eventType, @NonNull BanScope scope,
                                             @Nullable Duration ttl, @Nullable Verdict verdict,
                                             boolean rollbackOnNftFailure) {
        Row row = savedBan(bans, normalized, reason, source, eventType, scope, ttl, verdict);
        boolean nftApplied = nft.addBan(scope, normalized, ttlSeconds(ttl));
        if (!nftApplied && this.overlapsAnother(normalized)) {
            nftApplied = this.resynced();
        }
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
                                         @Nullable Duration ttl, @Nullable Verdict verdict) {
        Instant now = Now.instant();
        Row row = bans.createEmptyRow();
        row.set(BanModel.IP, normalized);
        row.set(BanModel.REASON, truncate(reason, 255));
        row.set(BanModel.SOURCE, source);
        row.set(BanModel.EVENT_TYPE, eventType);
        row.set(BanModel.SCOPE, scope.token());
        row.set(BanModel.EXPIRES_AT, ttl != null ? now.plus(ttl) : null);
        if (verdict != null) {
            row.set(BanModel.STEP, verdict.step());
            row.set(BanModel.SUSPECT, verdict.suspect().token());
            row.set(BanModel.SEEN_AT, verdict.seenAt().token());
            row.set(BanModel.USED_BY, verdict.use() == null ? null : verdict.use().token());
        }
        row.set(BanModel.ACTIVE, true);
        bans.save(row);
        return row;
    }

    private static @Nullable Long ttlSeconds(@Nullable Duration ttl) {
        return ttl != null ? ttl.toSeconds() : null;
    }

    /**
     * Bans an address in a scope anew (null ttl = permanent): every ban of it in force that refuses any of the same
     * traffic is lifted, a wider one too, and the new one written in ONE transaction, so the stored bans never pass through a moment without one; the kernel element is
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
        String normalized = this.bannableTarget(ip, scope);
        BanModel bans = Models.get(BanModel.class);
        Datasource datasource = bans.getResolvedDatasource();
        Row[] made = new Row[1];
        datasource.withTransaction(transaction -> {
            List<Row> replaced = activeBans(bans, normalized, scope::overlaps);
            Instant at = Now.instant();
            for (Row ban : replaced) {
                stampLifted(bans, ban, liftedBy, at);
            }
            Set<BanScope> scopes = new HashSet<>();
            replaced.forEach(ban -> scopes.add(BanScope.fromToken(ban.get(BanModel.SCOPE))));
            made[0] = savedBan(bans, normalized, reason, source, null, scope, ttl, null);
            datasource.afterTransactionDecision(decision -> {
                if (decision == Truth.FALSE) return;
                synchronized (this) {
                    // A lost reply can hide a durable ban. Only the table may tell the sweep what to program.
                    if (decision == Truth.UNDECIDED) this.kernelBehind = true;
                    recache(normalized);
                    if (decision == Truth.TRUE) replaceElement(scope, normalized, ttl, scopes);
                }
            });
        });
        Blast.log("BANS: banned", normalized, "again (" + source + "/" + scope.token() + ")",
            ttl != null ? "for " + ttl : "permanently");
        return made[0];
    }

    /**
     * Programs the kernel for a ban written anew: its own scope's old element goes first, those of others after it.
     *
     * @param replaced the scopes of the bans it replaced
     */
    private synchronized void replaceElement(@NonNull BanScope scope, @NonNull String normalized,
                                             @Nullable Duration ttl, @NonNull Set<BanScope> replaced) {
        boolean applied = !replaced.contains(scope) || nft.removeBan(scope, normalized);
        applied &= nft.addBan(scope, normalized, ttlSeconds(ttl));
        for (BanScope other : replaced) {
            applied &= other == scope || nft.removeBan(other, normalized);
        }
        this.kernelBehind |= !applied;
    }

    /** The active, unexpired row that refuses this key all a ban of the scope would. */
    private static @Nullable Row findActiveBan(@NonNull BanModel bans, @NonNull String normalized,
                                               @NonNull BanScope scope) {
        List<Row> active = activeBans(bans, normalized, own -> own.covers(scope));
        return active.isEmpty() ? null : active.getFirst();
    }

    /** @return every active, unexpired row banning this key in such a scope (a pre-scope row is WEB) */
    private static @NonNull List<Row> activeBans(@NonNull BanModel bans, @NonNull String normalized,
                                                 @NonNull Predicate<BanScope> scopes) {
        List<Row> active = new ArrayList<>();
        for (Row row : bans.find()
                .where(BanModel.IP.eq(normalized))
                .where(BanModel.ACTIVE.eq(true))
                .all()) {
            BanScope scope = BanScope.fromToken(row.get(BanModel.SCOPE));
            if (scope != null && scopes.test(scope) && BanModel.blockedNow(row, Now.instant())) {
                active.add(row);
            }
        }
        return active;
    }

    /**
     * Lift an active ban: stamps the lift columns on the ban row and removes the kernel
     * element. One over everything ends every ban of the address: whoever lifts it says the address is welcome. The
     * address's last ban in its scope lifted, the servers sharing the reputation are told of that scope.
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
        Instant at = Now.instant();
        stampLifted(bans, ban, liftedBy, at);
        noLongerRefused(bans, ban);
        String ip = ban.get(BanModel.IP);
        BanScope scope = BanScope.fromToken(ban.get(BanModel.SCOPE));
        if (ip == null || scope == null) {
            return;
        }
        for (Row narrower : activeBans(bans, ip, own -> own != scope && scope.covers(own))) {
            stampLifted(bans, narrower, liftedBy, at);
            noLongerRefused(bans, narrower);
        }
        List<Row> left = blockingNow(ip);
        if (left.stream().noneMatch(row -> covers(row, scope))) {
            int id = ban.get(BanModel.ID);
            boolean alone = left.isEmpty();
            bans.getResolvedDatasource().afterCommit(() -> this.lifts.lifted(id, addressOf(ip), scope, alone, at));
        }
    }

    /** Takes a ban that ended out of the kernel, where no other ban of its scope holds the address, and the cache. */
    private void noLongerRefused(@NonNull BanModel bans, @NonNull Row ban) {
        String ip = ban.get(BanModel.IP);
        if (ip == null) {
            return;
        }
        BanScope scope = scopeOf(ban);
        // A set holds the bans of one scope alone, so only another of the very same keeps the element.
        if (scope != null && activeBans(bans, ip, own -> own == scope).isEmpty()) {
            this.kernelBehind |= !nft.removeBan(scope, ip);
        }
        recache(ip);
    }

    /** Stamps the lift columns on the stored ban by its id; the kernel is not told. */
    private static void stampLifted(@NonNull BanModel bans, @NonNull Row ban, @Nullable String liftedBy,
                                    @NonNull Instant at) {
        bans.find().where(BanModel.ID.eq(Objects.requireNonNull(ban.get(BanModel.ID), "a stored ban")))
            .assign(BanModel.ACTIVE, false)
            .assign(BanModel.LIFTED_AT, at)
            .assign(BanModel.LIFTED_BY, truncate(liftedBy, 200))
            .updateAll();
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
     * @return the bans blocking the address now, in every scope, stored of itself or of its IPv6 /64; none for text no
     *     ban could name
     */
    public @NonNull List<Row> blockingNow(@NonNull String ip) {
        String normalized = normalizeBanTarget(ip.trim());
        if (normalized == null) {
            return List.of();
        }
        Set<String> keys = new HashSet<>(List.of(normalized, exactly(ip.trim())));
        keys.add(IpLiterals.subnetKey(addressOf(normalized)));
        List<Row> result = new ArrayList<>();
        for (Row row : Models.get(BanModel.class).find().where(BanModel.IP.in(List.copyOf(keys))).all()) {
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
        Map<String, Refused> cached = this.currentCache();
        if (cached != null) {
            // The sites' end is never before that of everything, which includes them.
            cached.values().removeIf(refused -> !stillBanned(refused.sites()));
        }
        return updated;
    }

    /**
     * Flush every kernel set and re-add every active DB ban with its remaining ttl, but for an address that became
     * protected after its ban: dropped, it could not even be answered, so the stored ban waits outside the kernel.
     */
    public synchronized void resyncNftables() {
        this.resynced();
    }

    /** @return whether the kernel took every ban that belongs in it */
    private synchronized boolean resynced() {
        List<NftService.ActiveBan> active = new ArrayList<>();
        Set<Integer> left = new HashSet<>();
        this.protections = ProtectedVisitors.version();
        Instant now = Now.instant();
        for (Row row : listActive()) {
            String ip = row.get(BanModel.IP);
            BanScope scope = scopeOf(row);
            if (ip == null || scope == null) {
                continue;
            }
            if (protection(ip) != null) {
                left.add(row.get(BanModel.ID));
                continue;
            }
            Instant expires = row.get(BanModel.EXPIRES_AT);
            Long ttl = expires != null ? Math.max(1, Duration.between(now, expires).toSeconds()) : null;
            active.add(new NftService.ActiveBan(scope, ip, ttl));
        }
        this.spared = left;
        // The kernel takes no ban inside another of its set. The wider one stands for both, and the sweeps put the
        // other back once it ends.
        Set<String> networks = new HashSet<>();
        active.stream().filter(ban -> ban.ip().indexOf('/') >= 0)
            .forEach(ban -> networks.add(NftService.setFor(ban.scope(), ban.ip()) + ban.ip()));
        boolean inside = !networks.isEmpty() && active.removeIf(ban -> ban.ip().indexOf('/') < 0
            && networks.contains(NftService.setFor(ban.scope(), ban.ip()) + IpLiterals.subnetKey(ban.ip())));
        boolean applied = nft.resync(active);
        this.kernelBehind = !applied || inside;
        return applied;
    }

    /** @return whether another stored ban is of the /64 this address is in, or of an address in this /64 */
    private boolean overlapsAnother(@NonNull String normalized) {
        String network = normalized.indexOf(':') < 0 ? null : IpLiterals.subnetKey(addressOf(normalized));
        return network != null && listActive().stream().map(ban -> ban.get(BanModel.IP))
            .anyMatch(ip -> ip != null && !ip.equals(normalized) && (ip.equals(network) || normalized.equals(network)
                && ip.indexOf(':') >= 0 && network.equals(IpLiterals.subnetKey(addressOf(ip)))));
    }

    /**
     * Resyncs the kernel sets when a firewall call failed since the last resync, or when an address with a ban became
     * protected or is no longer, so they end holding every stored ban and no lifted or protected one. Called by the
     * security sweep and after every change of what is protected.
     *
     * @return whether it resynced
     */
    public synchronized boolean reconcileKernel() {
        if (!this.kernelBehind && !this.sparesOthers()) {
            return false;
        }
        resyncNftables();
        return true;
    }

    /** @return whether other bans than at the last resync are of a protected address; the table is read only on a change */
    private boolean sparesOthers() {
        Object now = ProtectedVisitors.version();
        if (!this.nft.isEnabled() || this.protections == null || this.protections == now) {
            return false;
        }
        Set<Integer> spare = new HashSet<>();
        for (Row row : listActive()) {
            if (row.get(BanModel.IP) != null && protection(row.get(BanModel.IP)) != null) {
                spare.add(row.get(BanModel.ID));
            }
        }
        this.protections = now;
        // One lifted or ended meanwhile is in no kernel set either way.
        return !this.spared.containsAll(spare) || this.spared.stream().anyMatch(id -> !spare.contains(id)
            && Models.get(BanModel.class).find().where(BanModel.ID.eq(id)).where(BanModel.ACTIVE.eq(true)).count() > 0);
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

    /** Reads every active ban the proxy refuses into the memory anew: at boot, and where nothing is loaded. */
    public synchronized void refreshCache() {
        try {
            // Never an SSH ban: this cache IS the proxy's refusal, and whoever forgot a
            // password at SSH was never declared unwelcome on a customer's website.
            this.cache.refresh(Models.get(BanModel.class).getResolvedDatasource(), resolved ->
                Db.supply(resolved, () -> {
                    Map<String, Refused> refused = new ConcurrentHashMap<>();
                    for (Row row : listActive()) {
                        String ip = row.get(BanModel.IP);
                        if (ip != null && covers(row, BanScope.WEB)) {
                            refused.put(ip, refused.getOrDefault(ip, Refused.NOTHING).with(row));
                        }
                    }
                    return refused;
                }));
        } catch (RuntimeException e) {
            Blast.log("BANS: cache refresh failed -", e.getMessage());
        }
    }

    /**
     * Rereads one address's bans at the proxy after a write of one, whatever the table holds beside it. A read that fails
     * forgets everything, since the write may be durable: the next check loads it all again.
     */
    private void recache(@NonNull String normalized) {
        Map<String, Refused> cached = this.currentCache();
        if (cached == null) {
            refreshCache();
            return;
        }
        try {
            BanModel bans = Models.get(BanModel.class);
            Refused refused = Refused.NOTHING;
            for (Row ban : Db.supply(bans.getResolvedDatasource(), () ->
                    activeBans(bans, normalized, own -> own.covers(BanScope.WEB)))) {
                refused = refused.with(ban);
            }
            if (refused.sites() == null) {
                cached.remove(normalized);
            } else {
                cached.put(normalized, refused);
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
    private @Nullable Map<String, Refused> currentCache() {
        BanModel model = Models.get(BanModel.class);
        return model.resolvesDatasource() ? this.cache.peek(model.getResolvedDatasource()) : null;
    }

    // -----------------------------------------------------------------------
    // Safety
    // -----------------------------------------------------------------------

    /**
     * The stored/enforced key of a ban target ({@link ProtectedVisitors#keyOf}): v4 stays the exact (canonical)
     * address, a v6 address (or an already-keyed {@code <network>/64}) becomes
     * its canonical /64 CIDR string, or stays itself in a /64 shared with a server of ours.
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
        return ProtectedVisitors.keyOf(trimmed);
    }

    /**
     * CRITICAL SAFETY: never ban an address that is this installation's own
     * ({@link ProtectedVisitors}: loopback, local networks, its own addresses,
     * the {@code security.never_ban} allowlist, every linked server) -- a
     * poisoned or misread client IP must not be able to firewall the operator
     * (or the server itself) out. The literal pre-check guarantees no DNS
     * lookup ever happens on this path. A whole /64 is refused for one
     * protected address inside it.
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
        if (address == null) {
            return HohenheimMicrocopy.VIOLATIONS.of("ban_refusal_not_literal");
        }
        return slash < 0 ? ProtectedVisitors.refusal(address) : ProtectedVisitors.refusalOfNetwork(address);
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
