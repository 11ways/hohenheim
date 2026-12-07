package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusPools;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.instance.DeployFailure;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.OperationTold;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Map;

/**
 * Makes a btrfs pool count a container's root disk Hohenheim gave a size before the deploy says done: the pool's
 * quota groups are counted again through the privileged helper ({@link PrivilegedHelper.Verb#INCUS_QUOTA}) when they
 * say they are not counted or the root reads nothing, at most {@link #STARTS} times, and the deploy fails in words
 * naming the cause and what an operator does when it does not end counted within its budget.
 *
 * AIDEV-NOTE: measured on Kumulus 2026-12-07: the first root size of an existing container on a btrfs pool counted
 * nothing (the quota group read 0 with the data in it), and a manual {@code btrfs quota rescan} (1 minute) made it
 * read 93.10 GiB. The limit counts compressed on-disk bytes, not the sizes {@code du} adds. On daystrom 2026-12-07 a
 * pool whose quotas Incus enabled for that first size counted at once; the inconsistent state is reached there by
 * assigning a quota group without a rescan (IncusDiskSignalLiveTest).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class IncusRootDiskCount {

    /** The longest a deploy waits for the pool's count; Kumulus took a minute for 93 GiB. */
    public static final Duration BUDGET = Duration.ofMinutes(10);

    /**
     * How often one settle starts the pool's count at most: once, and once more only where the first ended with the
     * pool idle and still not counted; never a count per poll.
     */
    public static final int STARTS = 2;

    /** How often the pool is asked whether its count ended, at most; never more than a hundred asks per budget. */
    private static final Duration ASK_EVERY = Duration.ofSeconds(3);

    /** How often the run is told the count still runs. */
    private static final Duration TELL_EVERY = Duration.ofSeconds(30);

    /**
     * Why a root disk that reads nothing was left uncounted: each said in its own words by the
     * {@code deploy_failed_root_disk_uncounted} sentence, which matches on the token (RootDiskSizeTest drift-tests it).
     */
    public enum Cause {

        /** The pool was asked and did not end counted: its state as read and the command an operator runs. */
        COUNT("count"),

        /** The server's helper predates the count ({@link PrivilegedHelper.Verb#INCUS_QUOTA}): the installer's command. */
        HELPER_OLDER("helper_older"),

        /** The server has no helper to ask the pool through: the installer's command. */
        HELPER_MISSING("helper_missing"),

        /** The daemon is reached over https and the server has no ssh lane to ask its pool through. */
        NO_LANE("no_lane");

        private final String token;

        Cause(@NonNull String token) {
            this.token = token;
        }

        public @NonNull String token() {
            return this.token;
        }
    }

    /**
     * What the helper's {@code state} said: whether a count runs, and {@code yes}, {@code no}, {@code off} or
     * {@code unknown} (its read failed), of which only {@code yes} is counted.
     */
    record State(boolean running, @NonNull String consistent) {

        boolean counted() {
            return !this.running && "yes".equals(this.consistent);
        }

        /** @return the state as the helper printed it, for the run's words */
        @NonNull String said() {
            return "running " + (this.running ? "yes" : "no") + ", consistent " + this.consistent;
        }

        /** @return the state a helper printed, null for anything else */
        static @Nullable State of(@NonNull String printed) {
            Boolean running = null;
            String consistent = null;
            for (String line : printed.split("\n")) {
                String[] words = line.trim().split(" ");
                if (words.length != 2) {
                    continue;
                }
                if ("running".equals(words[0]) && ("yes".equals(words[1]) || "no".equals(words[1]))) {
                    running = "yes".equals(words[1]);
                } else if ("consistent".equals(words[0]) && words[1].matches("yes|no|off|unknown")) {
                    consistent = words[1];
                }
            }
            return running == null || consistent == null ? null : new State(running, consistent);
        }
    }

    /**
     * What one ask of the pool's state answered.
     *
     * @param state  the state, null when it could not be asked
     * @param cannot why it could not be asked, null when it was
     * @param said   the state or the failure as read, for the run's words
     */
    private record Asked(@Nullable State state, @Nullable Cause cannot, @NonNull String said) {
    }

    private final @NonNull IncusClient incus;
    private final @Nullable String serverName;
    private final @NonNull ProgressSink progress;
    private final @NonNull Duration budget;
    private final @NonNull Duration askEvery;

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
        Duration hundredth = budget.dividedBy(100);
        this.askEvery = hundredth.compareTo(ASK_EVERY) < 0 ? hundredth : ASK_EVERY;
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
     *                             naming the {@link Cause}
     * @throws IOException         when the daemon cannot be asked
     */
    public void settle(@NonNull String handle, @NonNull String pool, @NonNull IncusWorkloadType type)
            throws IOException {
        if (type != IncusWorkloadType.CONTAINER || !isBtrfs(pool)) {
            return;
        }
        HostShell shell = shell();
        Asked asked = ask(shell, pool);
        boolean nothing = readsNothing(handle, pool, type);
        State state = asked.state();
        if (!nothing && (state == null || state.counted())) {
            if (state == null) {
                Blast.log("INCUS ROOT DISK: the pool", pool, "of", handle, "could not be asked whether it counts -",
                    asked.said());
            }
            return;
        }
        if (shell == null || state == null) {
            throw uncounted(handle, pool, asked.cannot() == null ? Cause.COUNT : asked.cannot(), asked.said());
        }
        if ("off".equals(state.consistent())) {
            throw uncounted(handle, pool, Cause.COUNT, state.said());
        }
        tell(HohenheimMicrocopy.INSTANCE.of("root_disk_counting").withArg("pool", pool));
        Now.Deadline deadline = Now.deadline(this.budget);
        Now.Stopwatch told = Now.stopwatch();
        long toldNanos = 0;
        int started = 0;
        while (true) {
            if (!state.running()) {
                // A count this settle started that ended counted settles it. One that ended not counted, or a pool
                // that was never asked to count, is started again, at most STARTS times in all.
                if (started > 0 && state.counted()) {
                    if (readsNothing(handle, pool, type)) {
                        throw uncounted(handle, pool, Cause.COUNT, state.said() + ", and the root still reads nothing");
                    }
                    break;
                }
                if (started == STARTS) {
                    throw uncounted(handle, pool, Cause.COUNT, state.said());
                }
                HostShell.Result start = shell.run(script(shell, pool, "rescan"));
                if (!start.ok()) {
                    throw uncounted(handle, pool, Cause.COUNT, "the count did not start: "
                        + PrivilegedHelper.saidBy(start.text()));
                }
                started++;
            }
            if (deadline.passed()) {
                Blast.log("INCUS ROOT DISK: the pool", pool, "did not count", handle, "within", this.budget);
                throw uncounted(handle, pool, Cause.COUNT, state.said());
            }
            long elapsed = told.elapsedNanos();
            if (elapsed - toldNanos >= TELL_EVERY.toNanos()) {
                toldNanos = elapsed;
                tell(HohenheimMicrocopy.INSTANCE.of("root_disk_still_counting").withArg("pool", pool));
            }
            try {
                Pace.sleep(this.askEvery.compareTo(deadline.remaining()) < 0 ? this.askEvery : deadline.callBudget());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while the pool " + pool + " counted " + handle);
            }
            Asked again = ask(shell, pool);
            if (again.state() == null) {
                throw uncounted(handle, pool, Cause.COUNT, "it stopped answering: " + again.said());
            }
            state = again.state();
        }
        Long used = this.incus.volumeUsedBytes(pool, type.apiType(), handle);
        Blast.log("INCUS ROOT DISK: the pool", pool, "counted", handle, "again:", used, "bytes");
        Microcopy counted = HohenheimMicrocopy.INSTANCE.of("root_disk_counted").withArg("pool", pool)
            .withArg("used", used == null ? 0L : used);
        tell(counted);
        OperationTold.tell(counted);
    }

    /** @return the command an operator runs on the server to count the pool and wait for it */
    public static @NonNull String command(@NonNull String pool) {
        return "btrfs quota rescan -w " + PrivilegedHelper.INCUS_POOLS + "/" + pool;
    }

    private boolean isBtrfs(@NonNull String pool) throws IOException {
        for (IncusPools.Pool listed : IncusPools.listed(this.incus)) {
            if (listed.name().equals(pool)) {
                return IncusPools.BTRFS.equals(listed.driver());
            }
        }
        return false;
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

    /** @return what the pool says of its count, or why it could not be asked */
    private static @NonNull Asked ask(@Nullable HostShell shell, @NonNull String pool) {
        if (shell == null) {
            return new Asked(null, Cause.NO_LANE, "no ssh lane to the server");
        }
        HostShell.Result result = shell.run(script(shell, pool, "state"));
        if (result.ok()) {
            State state = State.of(result.text());
            return state == null ? new Asked(null, Cause.COUNT, "unreadable: " + PrivilegedHelper.saidBy(result.text()))
                : new Asked(state, null, state.said());
        }
        Cause cause = result.text().contains(PrivilegedHelper.TOO_OLD) ? Cause.HELPER_OLDER
            : result.text().contains(PrivilegedHelper.MISSING) ? Cause.HELPER_MISSING : Cause.COUNT;
        return new Asked(null, cause, PrivilegedHelper.saidBy(result.text()));
    }

    /** @return the helper's arm, or its lines in a root shell */
    static @NonNull String script(@NonNull HostShell shell, @NonNull String pool, @NonNull String action) {
        if (shell.elevated()) {
            return "pool=" + HostShell.quote(pool) + "; action=" + action + "; " + PrivilegedHelper.INCUS_QUOTA_LINES;
        }
        return PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.INCUS_QUOTA, pool, action);
    }

    private void tell(@NonNull Microcopy line) {
        this.progress.reportProgressMessage(HohenheimViolations.textOf(line));
    }

    /** @return the failure, its command the installer's where the helper is the cause, else the pool's count */
    private DeployFailure.@NonNull Named uncounted(@NonNull String handle, @NonNull String pool, @NonNull Cause cause,
                                                   @NonNull String said) {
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
