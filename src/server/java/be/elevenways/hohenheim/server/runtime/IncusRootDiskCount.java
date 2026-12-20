package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.PreflightFinding;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.QuotaCount;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes a btrfs pool count a container's root disk Hohenheim gave a size before the deploy says done, through the one
 * {@link QuotaCount}: when the pool says it is not counted or the root reads nothing, it is counted again, and the
 * deploy fails in words naming the cause and what an operator does when it does not end counted within its budget.
 * A pool whose count reads inconsistent (after a delete, a restore, or found by a sweep) is counted again by Hohenheim
 * itself ({@link #countAgain}).
 *
 * AIDEV-NOTE: measured on Kumulus 2026-12-07: the first root size of an existing container on a btrfs pool counted
 * nothing (the quota group read 0 with the data in it), and a manual {@code btrfs quota rescan} (1 minute) made it
 * read 93.10 GiB. The limit counts compressed on-disk bytes, not the sizes {@code du} adds. On daystrom 2026-12-07 a
 * pool whose quotas Incus enabled for that first size counted at once; the inconsistent state is reached there by
 * assigning a quota group without a rescan (IncusDiskSignalLiveTest), and on 2026-12-08 by the cleaner dropping a
 * deleted computer (QuotaCount).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusRootDiskCount {

    /** The longest a deploy waits for the pool's count; Kumulus took a minute for 93 GiB. */
    public static final Duration BUDGET = QuotaCount.BUDGET;

    private final @NonNull IncusClient incus;
    private final @Nullable String serverName;
    private final @NonNull ProgressSink progress;
    private final @NonNull Duration budget;

    /**
     * @param serverName the host record of the daemon, null for the controller's own machine's daemon
     * @param budget     the longest the count may take, {@link #BUDGET} outside a test
     */
    public IncusRootDiskCount(@NonNull IncusClient incus, @Nullable String serverName, @NonNull ProgressSink progress,
                              @NonNull Duration budget) {
        this.incus = incus;
        this.serverName = serverName;
        this.progress = progress;
        this.budget = budget;
    }

    /**
     * A later deploy's retry of a count that failed, for a root whose size is already the declared one: ONE daemon
     * read of the root's usage, and {@link #settle} only where it reads nothing.
     *
     * AIDEV-NOTE: the cost of every deploy of a sized container is that one read; the helper (an ssh round on a
     * remote server) is asked only for a root that reads nothing, which a counted root never does.
     */
    public void settleUnread(@NonNull String handle, @NonNull String pool, @NonNull IncusWorkloadType type)
            throws IOException {
        if (type != IncusWorkloadType.CONTAINER || !readsNothing(handle, pool, type)) {
            return;
        }
        settle(handle, pool, type);
    }

    /**
     * Makes the root volume of {@code handle} on {@code pool} counted, when the pool is a btrfs one. A pool whose
     * state cannot be asked (no helper of version 27, no ssh lane) leaves a root that reads data as it is.
     *
     * @throws DeployFailure.Named {@link DeployFailure#ROOT_DISK_UNCOUNTED} when it cannot be made counted in time,
     *                             naming the {@link QuotaCount.Cause}
     * @throws IOException         when the daemon cannot be asked
     */
    public void settle(@NonNull String handle, @NonNull String pool, @NonNull IncusWorkloadType type)
            throws IOException {
        if (type != IncusWorkloadType.CONTAINER || !isBtrfs(pool)) {
            return;
        }
        QuotaCount count = count(pool);
        QuotaCount.Asked asked = count.ask();
        boolean nothing = readsNothing(handle, pool, type);
        QuotaCount.State state = asked.state();
        if (!nothing && (state == null || state.counted())) {
            if (state == null) {
                Blast.log("INCUS ROOT DISK: the pool", pool, "of", handle, "could not be asked whether it counts -",
                    asked.said());
            }
            return;
        }
        try {
            state = count.settle(asked, nothing);
        } catch (QuotaCount.Uncounted failed) {
            Blast.log("INCUS ROOT DISK: the pool", pool, "did not count", handle, "-", failed.getMessage());
            throw uncounted(handle, pool, failed.reason(), failed.said());
        }
        if (readsNothing(handle, pool, type)) {
            throw uncounted(handle, pool, QuotaCount.Cause.COUNT, state.said() + ", and the root still reads nothing");
        }
        Long used = this.incus.volumeUsedBytes(pool, type.apiType(), handle);
        Blast.log("INCUS ROOT DISK: the pool", pool, "counted", handle, "again:", used, "bytes");
        Microcopy counted = HohenheimMicrocopy.INSTANCE.of("root_disk_counted").withArg("pool", pool)
            .withArg("used", used == null ? 0L : used);
        tell(counted);
        OperationTold.tell(counted);
    }

    /** The longest one background count waits for its pool before the next request or sweep asks again. */
    static final Duration AGAIN_BUDGET = Duration.ofMinutes(2);

    /**
     * The pools a background count found not counted and has not yet seen counted, by server record and pool
     * ({@link #key}): what a server's read says while Hohenheim counts one again.
     */
    private static final Set<String> COUNTING_AGAIN = ConcurrentHashMap.newKeySet();

    /**
     * Counts the btrfs pool again in the background where it says its count is inconsistent, so no size limit holds
     * there until it is counted: after a sized container's delete, after a restore of a guest's root, at a refusal
     * that says the pool is not counted and at every {@link #sweep}. One job per filesystem at a time, a request
     * while it runs folded into one more round ({@link QuotaCount#afterDelete}); a count is started only where the
     * pool reads inconsistent and no count runs, never where it reads counted, off or unknown.
     *
     * AIDEV-NOTE: measured on Daystrom 2026-12-20 (kernel 7.1.5): btrfs marks the pool's quota groups inconsistent
     * when its cleaner drops a subvolume born as a snapshot and written since while a later snapshot of it still
     * holds its tree; every Incus container is born a snapshot of its image, so Incus's own {@code snapshot restore}
     * does it. The live groups' numbers then equal a rescan's and a rescan took under a second, so the pool is
     * counted again by Hohenheim itself, never left for an operator's command. A server reached without a shell
     * of its own is asked nothing.
     */
    public void countAgain(@NonNull String pool) {
        HostShell shell = shell();
        if (shell == null) {
            return;
        }
        QuotaCount.afterDelete(shell.machine(), shell, PrivilegedHelper.INCUS_POOLS + "/" + pool,
            () -> this.serverName == null || server() != null, () -> countAgainNow(pool));
    }

    /** One round of {@link #countAgain}: the cleaning awaited, the pool asked, counted again where inconsistent. */
    private void countAgainNow(@NonNull String pool) {
        try {
            if (!isBtrfs(pool)) {
                String key = key(pool);
                if (key != null) {
                    COUNTING_AGAIN.remove(key);
                }
                return;
            }
        } catch (IOException unlisted) {
            Blast.log("INCUS ROOT DISK: the pools could not be listed to count", pool, "again -",
                unlisted.getMessage());
            return;
        }
        String unsynced = new QuotaCount(shell(), pool, PrivilegedHelper.QUOTA_AREAS_SINCE, AGAIN_BUDGET, () -> { },
            () -> { }).sync();
        if (unsynced != null) {
            Blast.log("INCUS ROOT DISK: what was deleted on the pool", pool, "was not waited for -", unsynced);
        }
        QuotaCount count = new QuotaCount(shell(), pool, PrivilegedHelper.Verb.INCUS_QUOTA.since(), AGAIN_BUDGET,
            () -> { }, () -> { });
        QuotaCount.Asked asked = count.ask();
        QuotaCount.State state = asked.state();
        String key = key(pool);
        QuotaCount.Standing standing = state == null ? QuotaCount.Standing.UNKNOWN : state.standing();
        switch (standing) {
            case COUNTED, OFF, UNKNOWN -> {
                // Unknown stays unknown: nothing is started and nothing is claimed of it, counted or not.
                if (key != null && COUNTING_AGAIN.remove(key)) {
                    Blast.log("INCUS ROOT DISK: the pool", pool, "of", this.serverName, "reads", asked.said(),
                        "again");
                }
                return;
            }
            case COUNTING, INCONSISTENT -> {
                if (key != null && COUNTING_AGAIN.add(key)) {
                    Blast.log("INCUS ROOT DISK: the pool", pool, "of", this.serverName, "is not counted (",
                        asked.said(), "): Hohenheim counts it again");
                }
            }
        }
        try {
            QuotaCount.State settled = count.settle(asked, false);
            if (key != null) {
                COUNTING_AGAIN.remove(key);
            }
            Blast.log("INCUS ROOT DISK: the pool", pool, "of", this.serverName, "is counted again:", settled.said());
        } catch (QuotaCount.Uncounted failed) {
            Blast.log("INCUS ROOT DISK: the pool", pool, "of", this.serverName, "is not counted yet -",
                failed.getMessage());
        } catch (InterruptedIOException interrupted) {
            Thread.currentThread().interrupt();
            Blast.log("INCUS ROOT DISK: the count of the pool", pool, "was interrupted");
        }
    }

    /** @return the key of {@code pool} of this daemon's server record in {@link #COUNTING_AGAIN}, null for none */
    private @Nullable String key(@NonNull String pool) {
        Row server = server();
        return server == null ? null : key(server, pool);
    }

    private static @NonNull String key(@NonNull Row server, @NonNull String pool) {
        return server.get(HostModel.ID) + "\t" + pool;
    }

    /**
     * Asks {@link #countAgain} of every btrfs pool of every Incus server that is not quarantined, as the five-minute
     * sweep of Incus servers runs it: a pool that reads counted is asked and nothing is started there.
     *
     * @return how many pools were handed to {@link #countAgain}
     */
    public static int sweep() {
        int asked = 0;
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (!HostModel.isIncus(server) || server.get(HostModel.QUARANTINED_AT) != null) {
                continue;
            }
            try {
                IncusClient client = IncusClients.forHost(server).capped(IncusPools.READ_TIMEOUT_MS);
                IncusRootDiskCount pools = new IncusRootDiskCount(client,
                    String.valueOf((Object) server.get(HostModel.NAME)), ProgressSink.SILENT, AGAIN_BUDGET);
                for (IncusPools.Pool pool : IncusPools.listed(client)) {
                    if (IncusPools.BTRFS.equals(pool.driver())) {
                        pools.countAgain(pool.name());
                        asked++;
                    }
                }
            } catch (IOException | RuntimeException unreachable) {
                // A server whose daemon does not answer has no pool to ask; its own checks say it does not answer.
            }
        }
        return asked;
    }

    /**
     * What a server's read says of its btrfs pools Hohenheim is counting again: one line each, none for a pool that
     * reads counted, or that no count found not counted.
     *
     * @return per server key its lines
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        for (String key : keys) {
            String prefix = key + "\t";
            for (String counting : COUNTING_AGAIN) {
                if (counting.startsWith(prefix)) {
                    String pool = counting.substring(prefix.length());
                    lines.computeIfAbsent(key, unused -> new ArrayList<>()).add(new RecordReadLines.Line(
                        IncusPools.READ_LINE + pool + " count", access.text(HohenheimMicrocopy.STORAGE_AREA
                            .of("incus_pool_counting_again").withArg("pool", pool))));
                }
            }
        }
        return lines;
    }

    /** @return whether a background count found {@code pool} of {@code server} not counted, not yet seen counted */
    public static boolean countingAgain(@NonNull Row server, @NonNull String pool) {
        return COUNTING_AGAIN.contains(key(server, pool));
    }

    /**
     * Asks the pool, where a container's root figures were not read, whether its count is not kept: inconsistent, or
     * a count runs; then it is asked to be counted again ({@link #countAgain}). A pool that reads counted, off or
     * unknown, or that could not be asked (no shell of its own, no helper), is asked nothing more and nothing starts.
     *
     * @return whether the pool was not counted and Hohenheim counts it again
     */
    public boolean countsAgain(@NonNull String pool) {
        if (shell() == null) {
            return false;
        }
        QuotaCount.State state = count(pool).ask().state();
        QuotaCount.Standing standing = state == null ? QuotaCount.Standing.UNKNOWN : state.standing();
        return switch (standing) {
            case COUNTING, INCONSISTENT -> {
                countAgain(pool);
                yield true;
            }
            case COUNTED, OFF, UNKNOWN -> false;
        };
    }

    /** The Incus check saying whether the server's btrfs pools keep the size limits given their roots. */
    public static final String POOL_ACCOUNTING_CHECK = "pool_accounting";

    /**
     * The {@link #POOL_ACCOUNTING_CHECK} of a server: passed where each btrfs pool counts (or counts nothing, its
     * quotas off), a warning naming the pools whose count is not kept, which the five-minute {@link #sweep} counts
     * again (a check starts nothing itself), and one naming those whose state could not be read, as it is not known
     * whether their limits hold.
     *
     * AIDEV-NOTE: quotas off is kept whatever the rescan's status says, short of a count that runs: no count can run
     * there, and helper 27 answered "running no" to any status but a running one, so a pool that never had quotas
     * gains no warning from helper 28's "running unknown" (review of 2026-12-08; daystrom says "no rescan operation in
     * progress" for such a filesystem, PrivilegedHelper.INCUS_QUOTA_LINES).
     *
     * @return the check, null for a server with no btrfs pool or whose pools could not be listed (storage_pool says so)
     */
    public static HostPreflight.@Nullable Check poolAccountingCheck(@NonNull IncusClient client, @NonNull Row server) {
        IncusRootDiskCount pools = new IncusRootDiskCount(client, String.valueOf((Object) server.get(HostModel.NAME)),
            ProgressSink.SILENT, BUDGET);
        List<String> kept = new ArrayList<>();
        List<String> uncounted = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        try {
            for (IncusPools.Pool pool : IncusPools.listed(client)) {
                if (!IncusPools.BTRFS.equals(pool.driver())) {
                    continue;
                }
                QuotaCount.Asked asked = pools.count(pool.name()).ask();
                QuotaCount.State state = asked.state();
                if (state != null && (state.counted() || (!state.counting() && "off".equals(state.consistent())))) {
                    kept.add(pool.name());
                } else if (state != null && (state.counting() || "no".equals(state.consistent()))) {
                    uncounted.add(pool.name());
                } else {
                    unknown.add(pool.name() + " (" + asked.said() + ")");
                }
            }
        } catch (IOException unlisted) {
            return null;
        }
        if (!uncounted.isEmpty()) {
            return HostPreflight.Check.of(POOL_ACCOUNTING_CHECK, HostPreflight.STATUS_WARN, false,
                PreflightFinding.POOL_ACCOUNTING_UNCOUNTED.with("pools", String.join(", ", uncounted)));
        }
        if (!unknown.isEmpty()) {
            return HostPreflight.Check.of(POOL_ACCOUNTING_CHECK, HostPreflight.STATUS_WARN, false,
                PreflightFinding.POOL_ACCOUNTING_UNKNOWN.with("pools", String.join(", ", unknown)));
        }
        return kept.isEmpty() ? null : HostPreflight.Check.of(POOL_ACCOUNTING_CHECK, HostPreflight.STATUS_PASS, false,
            PreflightFinding.POOL_ACCOUNTING_KEPT.with("pools", String.join(", ", kept)));
    }

    /** @return the command an operator runs on the server to count the pool and wait for it */
    public static @NonNull String command(@NonNull String pool) {
        return QuotaCount.command(PrivilegedHelper.INCUS_POOLS + "/" + pool);
    }

    private @NonNull QuotaCount count(@NonNull String pool) {
        return new QuotaCount(shell(), pool, PrivilegedHelper.Verb.INCUS_QUOTA.since(), this.budget,
            () -> tell(HohenheimMicrocopy.INSTANCE.of("root_disk_counting").withArg("pool", pool)),
            () -> tell(HohenheimMicrocopy.INSTANCE.of("root_disk_still_counting").withArg("pool", pool)));
    }

    /**
     * @param within the longest the read may take
     * @return what the btrfs pool says of its count and of the quota group of {@code handle}'s root, in one call
     *         ({@link QuotaCount#root})
     */
    public QuotaCount.@NonNull RootRead root(@NonNull String handle, @NonNull String pool, @NonNull Duration within) {
        return count(pool).root(handle, within);
    }

    /**
     * @return whether {@code pool} is a btrfs pool of the daemon, whose container roots are quota groups; false for a
     *         pool it lists with another driver, whose roots take the grow-only path (a lowering refused); null when
     *         the daemon lists no pool of that name, so what a root on it is on is unknown (grown as on origin, only a
     *         lowering refused: IncusRootLimit)
     * @throws IOException when the daemon does not list its pools; a deploy says it and keeps the root
     */
    public @Nullable Boolean onBtrfs(@NonNull String pool) throws IOException {
        for (IncusPools.Pool listed : IncusPools.listed(this.incus)) {
            if (listed.name().equals(pool)) {
                return IncusPools.BTRFS.equals(listed.driver());
            }
        }
        return null;
    }

    /**
     * @return the words saying the pool could not be asked for a container root's limit: the cause's, the command
     *         the installer's where the helper is the cause
     */
    public @NonNull Microcopy unread(@NonNull String pool, QuotaCount.@NonNull RootRead read) {
        QuotaCount.Cause cause = read.cannot() == null ? QuotaCount.Cause.COUNT : read.cannot();
        Row server = server();
        String command = switch (cause) {
            case HELPER_OLDER, HELPER_MISSING -> server == null ? command(pool)
                : PrivilegedHelperCheck.levelCommand(server);
            case COUNT, NO_LANE -> command(pool);
        };
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_limit_unread").withArg("pool", pool)
            .withArg("cause", cause.token()).withArg("command", command).withArg("said", read.said())
            .withArg("needed", PrivilegedHelper.ROOT_LIMIT_SINCE);
    }

    /**
     * @return the words saying a limit on a container root of {@code pool} cannot be judged while the pool's count
     *         stands as {@code state} says, each standing in its own words; an inconsistent pool is asked to be
     *         counted again ({@link #countAgain}), which its words then say
     */
    public @NonNull Microcopy notCounted(@NonNull String pool, QuotaCount.@NonNull State state) {
        if (state.standing() == QuotaCount.Standing.INCONSISTENT) {
            countAgain(pool);
        }
        String mount = PrivilegedHelper.INCUS_POOLS + "/" + pool;
        String command = switch (state.standing()) {
            case OFF -> "btrfs quota enable " + mount;
            case COUNTED, COUNTING, INCONSISTENT, UNKNOWN -> command(pool);
        };
        return HohenheimMicrocopy.VIOLATIONS.of("root_disk_pool_not_counted").withArg("pool", pool)
            .withArg("standing", state.standing().token()).withArg("command", command).withArg("said", state.said());
    }

    /** @return whether {@code pool} is a btrfs pool the daemon lists: a count is only ever started on one */
    private boolean isBtrfs(@NonNull String pool) throws IOException {
        return Boolean.TRUE.equals(onBtrfs(pool));
    }

    /** A container's root always holds its system, so no figure or zero is a count that has not run. */
    private boolean readsNothing(@NonNull String handle, @NonNull String pool, @NonNull IncusWorkloadType type)
            throws IOException {
        Long used = this.incus.volumeUsedBytes(pool, type.apiType(), handle);
        return used == null || used <= 0;
    }

    /** @return the record of the daemon's server, the controller's own for its own daemon */
    private @Nullable Row server() {
        HostModel servers = Models.get(HostModel.class);
        return this.serverName == null ? servers.findById(HostModel.localHostId()) : servers.findByName(this.serverName);
    }

    /**
     * @return the shell of the daemon's own machine, null when the record reaches its daemon over https with no shell
     *         on that machine (a local shell would be the controller's machine, not the pool's)
     */
    private @Nullable HostShell shell() {
        if (this.serverName == null) {
            return HostShell.local();
        }
        Row server = server();
        if (server == null || (HostModel.isIncusHttps(server) && !HostModel.hasSshLane(server))) {
            return null;
        }
        return HostShell.forHost(server);
    }

    private void tell(@NonNull Microcopy line) {
        this.progress.reportProgressMessage(HohenheimViolations.textOf(line));
    }

    /** @return the failure, its command the installer's where the helper is the cause, else the pool's count */
    private DeployFailure.@NonNull Named uncounted(@NonNull String handle, @NonNull String pool,
                                                   QuotaCount.@NonNull Cause cause, @NonNull String said) {
        Row server = server();
        // A helper cause comes only from a shell, which only a server's record gives (shell()).
        String command = switch (cause) {
            case HELPER_OLDER, HELPER_MISSING -> server == null ? command(pool)
                : PrivilegedHelperCheck.levelCommand(server);
            case COUNT, NO_LANE -> command(pool);
        };
        return new DeployFailure.Named(DeployFailure.ROOT_DISK_UNCOUNTED, "The root disk of '" + handle
            + "' on btrfs pool '" + pool + "' is not counted (" + cause.token() + "): " + said,
            Map.of("pool", pool, "command", command, "cause", cause.token(), "state", said));
    }
}
