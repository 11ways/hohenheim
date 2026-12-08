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
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Makes a btrfs pool count a container's root disk Hohenheim gave a size before the deploy says done, through the one
 * {@link QuotaCount}: when the pool says it is not counted or the root reads nothing, it is counted again, and the
 * deploy fails in words naming the cause and what an operator does when it does not end counted within its budget.
 * After a sized container is deleted the pool is counted again where the delete left it inconsistent.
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

    /**
     * Counts the btrfs pool again once a container whose root had a size was deleted from it, where the cleaning of
     * that delete left its count inconsistent: no size limit on the pool's filesystem holds until it is counted. Run
     * in the background after the delete answered ({@link QuotaCount#afterDelete}), one job per pool.
     *
     * AIDEV-NOTE: best-effort, as the container IS gone: a count that cannot run is logged once and shows on the
     * server's next check ({@link #POOL_ACCOUNTING_CHECK}); the next limit given on that filesystem asks before it says
     * done (a sized root's deploy, a folder's limit).
     */
    public void afterDelete(@NonNull String pool) {
        HostShell shell = shell();
        String machine = shell == null ? "https " + this.serverName : shell.machine();
        QuotaCount.afterDelete(machine, shell, PrivilegedHelper.INCUS_POOLS + "/" + pool,
            () -> this.serverName == null || server() != null, () -> countAfterDelete(pool));
    }

    private void countAfterDelete(@NonNull String pool) {
        try {
            if (!isBtrfs(pool)) {
                return;
            }
        } catch (IOException unlisted) {
            Blast.log("INCUS ROOT DISK: the pools could not be listed after a delete -", unlisted.getMessage());
            return;
        }
        QuotaCount count = count(pool);
        String unsynced = new QuotaCount(shell(), pool, PrivilegedHelper.QUOTA_AREAS_SINCE, this.budget, () -> { },
            () -> { }).sync();
        if (unsynced != null) {
            Blast.log("INCUS ROOT DISK: the pool", pool, "was not waited for after a delete -", unsynced);
        }
        try {
            QuotaCount.Asked asked = count.ask();
            QuotaCount.State state = count.settle(asked, false);
            Blast.log("INCUS ROOT DISK: the pool", pool, "counts after a delete:", state.said(),
                asked.state() != null && asked.state().counted() ? "(no count was needed)" : "(counted again)");
        } catch (QuotaCount.Uncounted failed) {
            Blast.log("INCUS ROOT DISK: the pool", pool, "is not counted after a delete -", failed.getMessage());
        } catch (InterruptedIOException interrupted) {
            Thread.currentThread().interrupt();
            Blast.log("INCUS ROOT DISK: the count of the pool", pool, "after a delete was interrupted");
        }
    }

    /** The Incus check saying whether the server's btrfs pools keep the size limits given their roots. */
    public static final String POOL_ACCOUNTING_CHECK = "pool_accounting";

    /**
     * The {@link #POOL_ACCOUNTING_CHECK} of a server: passed where each btrfs pool counts (or counts nothing, its
     * quotas off), a warning naming the pools whose count is not kept with the command that counts them, and one naming
     * those whose state could not be read, as it is not known whether their limits hold.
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
        List<String> commands = new ArrayList<>();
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
                    commands.add("sudo " + command(pool.name()));
                } else {
                    unknown.add(pool.name() + " (" + asked.said() + ")");
                }
            }
        } catch (IOException unlisted) {
            return null;
        }
        if (!uncounted.isEmpty()) {
            return HostPreflight.Check.of(POOL_ACCOUNTING_CHECK, HostPreflight.STATUS_WARN, false,
                PreflightFinding.POOL_ACCOUNTING_UNCOUNTED.with("pools", String.join(", ", uncounted),
                    "command", String.join("; ", commands)));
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
     *         stands as {@code state} says, each standing in its own words with what an operator does
     */
    public @NonNull Microcopy notCounted(@NonNull String pool, QuotaCount.@NonNull State state) {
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
