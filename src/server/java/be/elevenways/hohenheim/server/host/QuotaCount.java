package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * Makes a btrfs filesystem count its quota groups again through the helper's {@link PrivilegedHelper.Verb#INCUS_QUOTA}
 * (an Incus pool by name, a storage area by its root): a count is started at most {@link #STARTS} times and waited for
 * within a budget, never in a loop of its own and never longer.
 *
 * AIDEV-NOTE: measured on daystrom 2026-12-08 (kernel 7.1.5, btrfs-progs 7.1): while a filesystem calls its count
 * inconsistent, and while a rescan runs, no size limit on it holds (32 MB went into a 16 MB folder); a rescan of its
 * 19 GB took 0.25 s, Kumulus' 93 GiB pool about a minute. The kernel set the flag twice when its cleaner dropped a
 * subvolume the live computer journey's removal had deleted, its quota group still holding numbers ("to be deleted
 * qgroup 0/4802 has non-zero numbers"), about twenty seconds after the delete returned; eleven hand-made deletes did
 * not, so a delete asks {@link #sync} before the state, and a limit given asks the state before it says done.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class QuotaCount {

    /** The longest one settle waits for a count; Kumulus took a minute for 93 GiB. */
    public static final Duration BUDGET = Duration.ofMinutes(10);

    /**
     * How often one settle starts the count at most: once, and once more only where the first ended with the
     * filesystem idle and still not counted; never a count per poll.
     */
    public static final int STARTS = 2;

    /** How often the filesystem is asked whether its count ended, at most; never more than a hundred asks per budget. */
    private static final Duration ASK_EVERY = Duration.ofSeconds(3);

    /** How often the caller is told the count still runs. */
    private static final Duration TELL_EVERY = Duration.ofSeconds(30);

    /** How long the shell may take for {@code sync}: the helper's own bound of 120 seconds, and the round. */
    private static final long SYNC_SECONDS = 150;

    /**
     * Why a filesystem was left uncounted: each said in its own words by the caller's sentence, which matches on the
     * token (RootDiskSizeTest drift-tests the root disk's).
     */
    public enum Cause {

        /** It was asked and did not end counted: its state as read and the command an operator runs. */
        COUNT("count"),

        /** The server's helper predates what was asked: the installer's command. */
        HELPER_OLDER("helper_older"),

        /** The server has no helper to ask through: the installer's command. */
        HELPER_MISSING("helper_missing"),

        /** The daemon is reached over https and the server has no ssh lane to ask through. */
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
     * What the helper's {@code state} said: whether a count runs ({@code yes}, {@code no}, or {@code unknown} where the
     * rescan's own status could not be read), and {@code yes}, {@code no}, {@code off} or {@code unknown} (its read
     * failed), of which only an idle {@code yes} is counted.
     */
    public record State(@NonNull String running, @NonNull String consistent) {

        /** @return whether the rescan's own status says a count runs */
        public boolean counting() {
            return "yes".equals(this.running);
        }

        /** @return whether the rescan's own status says no count runs */
        public boolean idle() {
            return "no".equals(this.running);
        }

        public boolean counted() {
            return idle() && "yes".equals(this.consistent);
        }

        /** @return the state as the helper printed it, for the run's words */
        public @NonNull String said() {
            return "running " + this.running + ", consistent " + this.consistent;
        }

        /** @return where the count stands, judged as {@link #counted} judges it */
        public @NonNull Standing standing() {
            if (counted()) {
                return Standing.COUNTED;
            }
            if (counting()) {
                return Standing.COUNTING;
            }
            return switch (this.consistent) {
                case "off" -> Standing.OFF;
                case "no" -> Standing.INCONSISTENT;
                default -> Standing.UNKNOWN;
            };
        }

        /** @return the state a helper printed, null for anything else */
        static @Nullable State of(@NonNull String printed) {
            String running = null;
            String consistent = null;
            for (String line : printed.split("\n")) {
                String[] words = line.trim().split(" ");
                if (words.length != 2) {
                    continue;
                }
                if ("running".equals(words[0]) && words[1].matches("yes|no|unknown")) {
                    running = words[1];
                } else if ("consistent".equals(words[0]) && words[1].matches("yes|no|off|unknown")) {
                    consistent = words[1];
                }
            }
            return running == null || consistent == null ? null : new State(running, consistent);
        }
    }

    /**
     * Where a filesystem's count stands, as a {@link State} says it: only {@link #COUNTED} lets a size limit be judged
     * against what a quota group references. The token is what a caller's sentence matches on (RootDiskSizeTest
     * drift-tests the root disk's).
     */
    public enum Standing {

        /** No count runs and the count is consistent. */
        COUNTED("counted"),

        /** A count runs now. */
        COUNTING("counting"),

        /** No count runs and the count is inconsistent: no limit holds until it is counted again. */
        INCONSISTENT("inconsistent"),

        /** Quotas are switched off: the filesystem counts nothing and holds no limit. */
        OFF("off"),

        /** The helper could not read whether a count runs or whether it is consistent. */
        UNKNOWN("unknown");

        private final String token;

        Standing(@NonNull String token) {
            this.token = token;
        }

        public @NonNull String token() {
            return this.token;
        }
    }

    /**
     * What one ask of the state answered.
     *
     * @param state  the state, null when it could not be asked
     * @param cannot why it could not be asked, null when it was
     * @param said   the state or the failure as read, for the caller's words
     */
    public record Asked(@Nullable State state, @Nullable Cause cannot, @NonNull String said) {
    }

    /** The filesystem did not end counted, with why and what was read. */
    public static final class Uncounted extends Exception {

        private final @NonNull Cause cause;
        private final @NonNull String said;

        Uncounted(@NonNull Cause cause, @NonNull String said) {
            super(cause.token() + ": " + said);
            this.cause = cause;
            this.said = said;
        }

        public @NonNull Cause reason() {
            return this.cause;
        }

        public @NonNull String said() {
            return this.said;
        }
    }

    private final @Nullable HostShell shell;
    private final @NonNull String target;
    private final int since;
    private final @NonNull Duration budget;
    private final @NonNull Duration askEvery;
    private final @NonNull Runnable starting;
    private final @NonNull Runnable still;

    /**
     * @param shell    the shell of the filesystem's own machine, null where there is none to ask through
     * @param target   an Incus pool's name, or a storage area's root
     * @param since    the helper version the asks need: the verb's own for a pool, {@link
     *                 PrivilegedHelper#QUOTA_AREAS_SINCE} for an area
     * @param starting told once, just before the first count starts
     * @param still    told every half minute while the count runs
     */
    public QuotaCount(@Nullable HostShell shell, @NonNull String target, int since, @NonNull Duration budget,
                      @NonNull Runnable starting, @NonNull Runnable still) {
        this.shell = shell;
        this.target = target;
        this.since = since;
        this.budget = budget;
        Duration hundredth = budget.dividedBy(100);
        this.askEvery = hundredth.compareTo(ASK_EVERY) < 0 ? hundredth : ASK_EVERY;
        this.starting = starting;
        this.still = still;
    }

    /** @return what the filesystem says of its count, or why it could not be asked */
    public @NonNull Asked ask() {
        if (this.shell == null) {
            return new Asked(null, Cause.NO_LANE, "no ssh lane to the server");
        }
        HostShell.Result result = this.shell.run(script("state"));
        if (result.ok()) {
            State state = State.of(result.text());
            return state == null ? new Asked(null, Cause.COUNT, "unreadable: " + PrivilegedHelper.saidBy(result.text()))
                : new Asked(state, null, state.said());
        }
        return new Asked(null, causeOf(result), PrivilegedHelper.saidBy(result.text()));
    }

    /**
     * Waits, two minutes at most, until every subvolume deleted on the filesystem is cleaned, after which the kernel
     * has said whether that left its count inconsistent.
     *
     * @return null once cleaned, else what was said
     */
    public @Nullable String sync() {
        if (this.shell == null) {
            return "no ssh lane to the server";
        }
        HostShell.Result result = this.shell.run(script("sync"), SYNC_SECONDS);
        return result.ok() ? null : PrivilegedHelper.saidBy(result.text());
    }

    /**
     * What the pool says of a container's root disk ({@link PrivilegedHelper#INCUS_QUOTA_LINES} {@code root}), read in
     * one call: the state of the pool's count, then the root's quota group.
     *
     * @param state           the pool's count as the {@code state} action prints it
     * @param limitBytes      the quota group's limit, null where it has none
     * @param referencedBytes what the quota group references, which is what the limit counts; null where the pool
     *                        printed no figures (quotas off, no quota group)
     */
    public record Root(@NonNull State state, @Nullable Long limitBytes, @Nullable Long referencedBytes) {

        /**
         * @return the root a helper printed, null for anything else: a figure that is no count of bytes, one past
         *         {@link Long#MAX_VALUE} included, makes the whole read unreadable
         */
        static @Nullable Root of(@NonNull String printed) {
            State state = State.of(printed);
            if (state == null) {
                return null;
            }
            Long referenced = null;
            Long limit = null;
            boolean limited = false;
            boolean none = false;
            for (String line : printed.split("\n")) {
                String[] words = line.trim().split(" ");
                if (words.length != 2) {
                    continue;
                }
                switch (words[0]) {
                    case "referenced" -> {
                        referenced = bytes(words[1]);
                        if (referenced == null) {
                            return null;
                        }
                    }
                    case "limit" -> {
                        limited = true;
                        if (!"none".equals(words[1])) {
                            limit = bytes(words[1]);
                            if (limit == null) {
                                return null;
                            }
                        }
                    }
                    case "figures" -> none = "none".equals(words[1]);
                    default -> {
                    }
                }
            }
            if (none) {
                return new Root(state, null, null);
            }
            return referenced == null || !limited ? null : new Root(state, limit, referenced);
        }

        /** @return the bytes a helper printed, null for anything that is no count of bytes a long holds */
        private static @Nullable Long bytes(@NonNull String printed) {
            if (!printed.matches("\\d{1,19}")) {
                return null;
            }
            try {
                return Long.parseLong(printed);
            } catch (NumberFormatException past) {
                return null;
            }
        }
    }

    /**
     * What one read of a container's root disk answered.
     *
     * @param root   the root, null when it could not be read
     * @param cannot why it could not be read, null when it was
     * @param said   the root or the failure as read, for the caller's words
     */
    public record RootRead(@Nullable Root root, @Nullable Cause cannot, @NonNull String said) {
    }

    /**
     * Reads the state of this Incus pool's count and the quota group of {@code container}'s root on it, in one call
     * through a helper of {@link PrivilegedHelper#ROOT_LIMIT_SINCE} or later.
     *
     * @param within the longest the call may take, at least a second: the shell's whole seconds round it DOWN, so the
     *               call never outlasts it
     * @return what the pool says, or why it could not be asked
     */
    public @NonNull RootRead root(@NonNull String container, @NonNull Duration within) {
        if (this.shell == null) {
            return new RootRead(null, Cause.NO_LANE, "no ssh lane to the server");
        }
        HostShell.Result result = this.shell.run(script(this.shell, this.target,
            Math.max(this.since, PrivilegedHelper.ROOT_LIMIT_SINCE), "root", container),
            Math.max(1, within.toMillis() / 1000));
        if (result.ok()) {
            Root root = Root.of(result.text());
            return root == null ? new RootRead(null, Cause.COUNT, "unreadable: "
                + PrivilegedHelper.saidBy(result.text()))
                : new RootRead(root, null, root.state().said() + (root.referencedBytes() == null ? ", no figures"
                    : ", limit " + (root.limitBytes() == null ? "none" : root.limitBytes()) + ", referenced "
                    + root.referencedBytes()));
        }
        return new RootRead(null, causeOf(result), PrivilegedHelper.saidBy(result.text()));
    }

    /**
     * Makes the filesystem counted, starting from what {@code asked} read: left alone when it is, unless
     * {@code force} asks one count anyway; otherwise counted again at most {@link #STARTS} times within the budget.
     *
     * AIDEV-NOTE: whether to start a count is decided by the rescan's own status alone: a count is started only while
     * it says none runs; one that runs, or a status that could not be read, is waited for, never started again nor
     * refused before the budget ends (review of 2026-12-08: an unreadable status read as idle started a second count).
     *
     * @return the counted state
     * @throws Uncounted            when it could not be asked, is switched off, or did not end counted in time
     * @throws InterruptedIOException when the wait is interrupted
     */
    public @NonNull State settle(@NonNull Asked asked, boolean force) throws Uncounted, InterruptedIOException {
        State state = asked.state();
        if (state == null) {
            throw new Uncounted(asked.cannot() == null ? Cause.COUNT : asked.cannot(), asked.said());
        }
        if (state.counted() && !force) {
            return state;
        }
        if ("off".equals(state.consistent())) {
            throw new Uncounted(Cause.COUNT, state.said());
        }
        HostShell shell = Objects.requireNonNull(this.shell, "a state was read through a shell");
        this.starting.run();
        Now.Deadline deadline = Now.deadline(this.budget);
        Now.Stopwatch told = Now.stopwatch();
        long toldNanos = 0;
        int started = 0;
        while (true) {
            if (state.idle()) {
                // A filesystem that ended counted settles it: by a count this settle started, or, unless one was asked
                // for, by one another started (a status that could not be read meanwhile). One that ended not counted,
                // or a filesystem that was never asked to count, is started again, at most STARTS times in all.
                if (state.counted() && (started > 0 || !force)) {
                    return state;
                }
                if (started == STARTS) {
                    throw new Uncounted(Cause.COUNT, state.said());
                }
                HostShell.Result start = shell.run(script("rescan"));
                if (!start.ok()) {
                    throw new Uncounted(causeOf(start), "the count did not start: "
                        + PrivilegedHelper.saidBy(start.text()));
                }
                started++;
            }
            if (deadline.passed()) {
                throw new Uncounted(Cause.COUNT, state.said());
            }
            long elapsed = told.elapsedNanos();
            if (elapsed - toldNanos >= TELL_EVERY.toNanos()) {
                toldNanos = elapsed;
                this.still.run();
            }
            try {
                Pace.sleep(this.askEvery.compareTo(deadline.remaining()) < 0 ? this.askEvery : deadline.callBudget());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while " + this.target + " counted");
            }
            Asked again = ask();
            if (again.state() == null) {
                throw new Uncounted(again.cannot() == null ? Cause.COUNT : again.cannot(),
                    "it stopped answering: " + again.said());
            }
            state = again.state();
        }
    }

    /** The background lane of the counts after a delete, a few filesystems at a time. */
    private static final JobRunnerGroup.Member AFTER_DELETE =
        RuntimeJobs.GROUP.member("hh-quota-count", JobRunnerGroup.StopMode.CANCEL, 4);

    /** One request of {@link #afterDelete}: its work, and what completes once a round ran it or the work after it. */
    private record Request(@NonNull Runnable work, @NonNull CompletableFuture<Void> done) {
    }

    /** Per filesystem whose count after a delete runs: the request asked since its last round began, null for none. */
    private static final Map<String, AtomicReference<Request>> ASKED_AGAIN = new HashMap<>();

    /** The most rounds one job after deletes runs; a request left when they are spent waits for the next delete. */
    static final int ROUNDS = 3;

    /**
     * Runs {@code work}, the wait for a delete's cleaning and the count after it, in the background once the delete
     * answered: one job per FILESYSTEM at a time, keyed by its UUID ({@link #filesystem}), so a storage area and an
     * Incus pool on one filesystem never count it twice at once; a request while it runs is folded into one more round
     * of it (the latest request's work), at most {@link #ROUNDS} rounds in all, and no round runs once its server is
     * gone. No delete waits on the count; it holds no lock or lease of what was deleted; whoever GIVES a limit still
     * verifies the count first.
     *
     * AIDEV-NOTE: daystrom holds its first storage area (/opt/hohenheim/data/volumes) and Incus' pool "default" on one
     * btrfs filesystem, /dev/sda2; keyed by mount point and pool they counted it twice (review of 2026-12-08). A
     * filesystem whose UUID cannot be read is keyed by its path, as before.
     *
     * @param machine the filesystem's machine ({@link HostShell#machine}), or what names a server reached otherwise
     * @param shell   the shell its UUID is read through, null where there is none
     * @param path    a path on the filesystem: an area's root, or a pool's mount point
     * @param present whether the filesystem's server is still recorded, asked before every round
     * @param work    bounded by its own budget, catching and logging its own failure
     * @return completed once the round that ran this request's work (or the work of one folded over it) ended, or
     *         once the job ended without running it; never completed where the job never started, so a caller that
     *         waits on it bounds its wait
     */
    public static @NonNull CompletableFuture<Void> afterDelete(@NonNull String machine, @Nullable HostShell shell,
                                                               @NonNull String path, @NonNull BooleanSupplier present,
                                                               @NonNull Runnable work) {
        Request request = new Request(work, new CompletableFuture<>());
        AFTER_DELETE.get().fireAndForget(() -> {
            String key;
            try {
                String uuid = shell == null ? null : filesystem(shell, path).uuid();
                key = machine + "\t" + (uuid == null ? "path " + path : "uuid " + uuid);
            } catch (RuntimeException unread) {
                request.done().complete(null);
                Blast.log("QUOTA COUNT: the filesystem of", path, "was not read -", unread.getMessage());
                return;
            }
            AtomicReference<Request> asked;
            synchronized (ASKED_AGAIN) {
                AtomicReference<Request> running = ASKED_AGAIN.get(key);
                if (running != null) {
                    Request folded = running.getAndSet(request);
                    if (folded != null) {
                        request.done().whenComplete((unused, failure) -> folded.done().complete(null));
                    }
                    return;
                }
                asked = new AtomicReference<>(request);
                ASKED_AGAIN.put(key, asked);
            }
            try {
                for (int round = 0; ; round++) {
                    boolean recorded = present.getAsBoolean();
                    Request next;
                    synchronized (ASKED_AGAIN) {
                        next = asked.getAndSet(null);
                        if (next == null || round == ROUNDS || !recorded) {
                            ASKED_AGAIN.remove(key);
                        }
                    }
                    if (next == null) {
                        return;
                    }
                    if (round == ROUNDS || !recorded) {
                        next.done().complete(null);
                        Blast.log("QUOTA COUNT: the counts of", key, "after deletes end here -", !recorded
                            ? "its server is no longer recorded"
                            : "they ran " + ROUNDS + " rounds; the next delete counts again");
                        return;
                    }
                    try {
                        next.work().run();
                    } finally {
                        next.done().complete(null);
                    }
                }
            } catch (RuntimeException failed) {
                Request left;
                synchronized (ASKED_AGAIN) {
                    ASKED_AGAIN.remove(key);
                    left = asked.getAndSet(null);
                }
                if (left != null) {
                    left.done().complete(null);
                }
                Blast.log("QUOTA COUNT: the count of", key, "after a delete failed -", failed.getMessage());
            }
        });
        return request.done();
    }

    /**
     * Waits until no count asked through {@link #afterDelete} is queued or running, for a caller that must know they
     * ended before it reads what they left.
     *
     * @return false when one still ran at the timeout
     */
    public static boolean awaitCounts(@NonNull Duration timeout) {
        return AFTER_DELETE.awaitIdle(timeout);
    }

    /** @return whether a record names the machine a shell reaches ({@link HostShell#machine}); ours always is */
    public static boolean machineRecorded(@NonNull String machine) {
        if (machine.isEmpty()) {
            return true;
        }
        for (Row server : Models.get(HostModel.class).find().noCache().all()) {
            if (machine.equals(HostShell.machineOf(server))) {
                return true;
            }
        }
        return false;
    }

    /**
     * What a path's btrfs filesystem says without root, read off sysfs in one round.
     *
     * @param uuid         the filesystem's UUID, null where it could not be read
     * @param inconsistent whether the kernel says its count is inconsistent, null where its flag cannot be read
     */
    public record Filesystem(@Nullable String uuid, @Nullable Boolean inconsistent) {
    }

    /** The read {@link #filesystem} runs: the kernel's flag (1 while inconsistent, else 0 or unread), then the UUID. */
    static final String FILESYSTEM_LINES = "u=$(findmnt -no UUID --target @ROOT@ || true);"
        + " f=\"/sys/fs/btrfs/$u/qgroups/inconsistent\"; if [ -n \"$u\" ] && [ -r \"$f\" ]; then cat \"$f\";"
        + " else echo unread; fi; if [ -n \"$u\" ]; then echo \"filesystem $u\"; fi";

    /** @return what the btrfs filesystem {@code path} lies on says, each part null where it could not be read */
    public static @NonNull Filesystem filesystem(@NonNull HostShell shell, @NonNull String path) {
        HostShell.Result read = shell.run(FILESYSTEM_LINES.replace("@ROOT@", HostShell.quote(path)));
        if (!read.ok()) {
            return new Filesystem(null, null);
        }
        String uuid = null;
        Boolean inconsistent = null;
        List<String> lines = read.text().strip().lines().map(String::strip).toList();
        for (String line : lines) {
            if (line.matches("filesystem [0-9A-Fa-f-]{8,64}")) {
                uuid = line.substring("filesystem ".length());
            }
        }
        if (!lines.isEmpty()) {
            inconsistent = "1".equals(lines.getFirst()) ? Boolean.TRUE : "0".equals(lines.getFirst()) ? Boolean.FALSE
                : null;
        }
        return new Filesystem(uuid, inconsistent);
    }

    /** @return the command an operator runs on the server to count the filesystem and wait for it */
    public static @NonNull String command(@NonNull String path) {
        return "btrfs quota rescan -w " + path;
    }

    /** @return the helper's arm, or its lines in a root shell */
    private @NonNull String script(@NonNull String action) {
        HostShell shell = Objects.requireNonNull(this.shell);
        return script(shell, this.target, this.since, action);
    }

    /**
     * @return the helper's arm for {@code action} on {@code target}, or its lines in a root shell after the roots of
     *         the storage areas the records of its machine hold, which the lines judge an area's root by as the
     *         helper's arm judges it by its own
     */
    public static @NonNull String script(@NonNull HostShell shell, @NonNull String target, int since,
                                        @NonNull String action) {
        return script(shell, target, since, action, null);
    }

    /** {@link #script(HostShell, String, int, String)} for an action that names a container ({@code root}). */
    static @NonNull String script(@NonNull HostShell shell, @NonNull String target, int since,
                                  @NonNull String action, @Nullable String name) {
        if (shell.elevated()) {
            List<String> areas = target.startsWith("/") ? StorageAreas.rootsOnMachine(shell.machine()) : List.of();
            return "set --" + HostShell.quoteEach(areas) + "; pool=" + HostShell.quote(target) + "; action=" + action
                + (name == null ? "" : "; name=" + HostShell.quote(name)) + "; " + PrivilegedHelper.INCUS_QUOTA_LINES;
        }
        return name == null ? PrivilegedHelper.throughHelper(shell, since, PrivilegedHelper.Verb.INCUS_QUOTA, target,
            action) : PrivilegedHelper.throughHelper(shell, since, PrivilegedHelper.Verb.INCUS_QUOTA, target, action,
            name);
    }

    private static @NonNull Cause causeOf(HostShell.@NonNull Result result) {
        return result.text().contains(PrivilegedHelper.TOO_OLD) ? Cause.HELPER_OLDER
            : result.text().contains(PrivilegedHelper.MISSING) ? Cause.HELPER_MISSING : Cause.COUNT;
    }
}
