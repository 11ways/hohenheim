package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerReconciler;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.runtime.ExecFrames;
import be.elevenways.hohenheim.server.runtime.FramedExec;
import be.elevenways.hohenheim.server.runtime.KillTries;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.coerce.PrimitiveCoercion;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * THE task sandboxes of an app: made within its budget on its server, one command or file at a time, destroyed on
 * request, when idle, with their app, and when the sweep finds a container without a row or a row without one.
 *
 * AIDEV-NOTE: every limit is Hohenheim's: the memory, CPU, process, folder and /tmp sizes come from the installation
 * (SandboxLimits) and are stamped by the confined hardening profile, the command runs under a deadline this class
 * sets, its output is cut where CommandOutput says, and a file in or out passes the file limit on the wire. An app
 * asks only an image of its budget, a memory up to the installation's and a shorter time. Its budget is charged what
 * its server gives each sandbox: its memory plus its working folder, which lives in that memory.
 *
 * AIDEV-NOTE: every command, ended or past its deadline, is followed by a second exec of {@code kill -KILL -1} as
 * the sandbox's user: it ends every process of that user but the keeper (pid 1, which the kernel shields from a signal
 * it does not handle) and the kill itself, so nothing a command started outlives it, while the working folder and the
 * sandbox stay (measured live, 2026-12-07). The Engine API has no exec kill. The keeper is a shell loop for the same
 * reason: a sleep it runs that the kill ends is started again. Every allowed image therefore needs a POSIX sh at
 * /bin/sh. Nothing Hohenheim runs inside looks a program up on the image's PATH: the shell is named by its absolute
 * path, the kill is the shell's builtin, and the file scripts set a PATH of the root's own folders, which a sandbox
 * cannot write (its root is read-only, to the daemon's archive writes too: measured on Daystrom, 2026-12-07).
 *
 * AIDEV-NOTE: a file goes in and out through an exec as the sandbox's own user (PUT_SCRIPT, GET_SCRIPT), never
 * through the daemon's archive API, which resolves the path inside the container as root and follows a link the
 * sandbox made (measured: a PUT over a folder replaced the folder). A race the sandbox runs against the script can
 * only reach what its own user can already reach with a command.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class Sandboxes {

    /** The uid and gid every process of a sandbox runs as, and the owner of its working folder. */
    public static final long UID = 1000;

    /** Where the working folder is mounted, and every command's working directory. */
    public static final String WORK_PATH = "/work";

    /** The shell every script of Hohenheim's own runs in, by its absolute path. */
    private static final String SHELL = "/bin/sh";

    /** The PATH a script of Hohenheim's own looks a program up on: folders of the read-only root alone. */
    private static final String FIXED_PATH = "PATH=/usr/sbin:/usr/bin:/sbin:/bin; export PATH; ";

    /** The keeper: the sandbox's first process, which never ends on its own. */
    public static final List<String> KEEPER = List.of(SHELL, "-c", FIXED_PATH + "while :; do sleep 3600; done");

    /**
     * Ends every process of the sandbox's user but the keeper; {@code kill} is the shell's builtin. Its status 1 means
     * nothing was left to signal, which is a success: busybox sh, dash and bash all answer 1 to {@code kill -KILL -1}
     * with nothing but pid 1 and the kill itself (measured on darkshire's Docker 29.8.1, 2026-12-07); signalling -1
     * cannot fail on permission, as it reaches only processes the user may signal.
     */
    public static final List<String> KILL_ALL = List.of(SHELL, "-c", "kill -KILL -1 2>/dev/null || [ $? -eq 1 ]");

    /** The status an exec answers when the daemon could not start it in the sandbox (no free process slot). */
    private static final int EXEC_NOT_STARTED = 128;

    /** Prints the sandbox's own memory events, with the shell's builtins alone. */
    public static final List<String> MEMORY_EVENTS = List.of(SHELL, "-c",
        "while read -r line; do echo \"$line\"; done < /sys/fs/cgroup/memory.events");

    /** The put script's name ({@code $0}), which says what an exec is in a daemon's list. */
    public static final String PUT_NAME = "hohenheim-put";

    /** The get script's name ({@code $0}). */
    public static final String GET_NAME = "hohenheim-get";

    /**
     * Writes its standard input, exactly {@code $1} bytes, as the file {@code $3} of the folder {@code $2}: exit 3 for a
     * missing folder, 4 for a folder outside the working folder or a link, folder or special file where the file
     * goes, 5 when the write failed (the folder is full); it takes the whole input whatever it answers, as the exec
     * has no end of input to give it.
     */
    static final String PUT_SCRIPT = FIXED_PATH
        + "n=$1; r=$(realpath \"$2\" 2>/dev/null) || { head -c \"$n\" >/dev/null; exit 3; }; "
        + "case \"$r\" in /work|/work/*) ;; *) head -c \"$n\" >/dev/null; exit 4;; esac; "
        + "[ -d \"$r\" ] || { head -c \"$n\" >/dev/null; exit 3; }; "
        + "t=\"$r/$3\"; "
        + "if [ -L \"$t\" ] || { [ -e \"$t\" ] && [ ! -f \"$t\" ]; }; then head -c \"$n\" >/dev/null; exit 4; fi; "
        + "head -c \"$n\" | { cat > \"$t\" || { cat >/dev/null; exit 5; }; }";

    /**
     * Prints the file {@code $3} of the folder {@code $2}: exit 3 when nothing is there, 4 for a link, a folder, a
     * special file or a path that resolves outside the working folder ({@code $1} is the limit the caller counts).
     */
    static final String GET_SCRIPT = FIXED_PATH
        + "t=\"$2/$3\"; { [ -e \"$t\" ] || [ -L \"$t\" ]; } || exit 3; [ -L \"$t\" ] && exit 4; "
        + "r=$(realpath \"$t\" 2>/dev/null) || exit 3; "
        + "case \"$r\" in /work/*) ;; *) exit 4;; esac; "
        + "[ -f \"$r\" ] || exit 4; exec cat \"$r\"";

    /** The longest a command's words may be in all, and how many words it may have. */
    static final int MAX_COMMAND_CHARS = 64 * 1024;
    static final int MAX_COMMAND_WORDS = 1024;

    /** How long an exec's own housekeeping (the kill, the memory count) may take. */
    private static final long HOUSEKEEPING_MS = 10_000;

    /** How long a sandbox may stay starting before the sweep takes it for a start that never ended, every tier's. */
    static final Duration START_GRACE = Duration.ofMinutes(10);

    /** How long a make waits for another make of the same app, and a destroyer for a make, every tier's. */
    static final int MAKE_WAIT_SECONDS = 10;
    static final int DESTROY_WAIT_SECONDS = 60;

    private static final LeaseKeys APP_LEASES = LeaseKeys.declare(HohenheimIds.id("sandbox_app"),
        "hohenheim_sandbox_app_");
    private static final LeaseKeys USE_LEASES = LeaseKeys.declare(HohenheimIds.id("sandbox_use"),
        "hohenheim_sandbox_use_");

    /**
     * How one command ended: its exit code (-1 when its deadline ended it), whether its memory limit killed it, and
     * whether the sandbox was destroyed after it because what it left behind could not be ended.
     */
    public record ExecOutcome(int exitCode, boolean timedOut, boolean memoryKilled, boolean destroyed) {}

    private Sandboxes() {
    }

    /** @return the container name of a sandbox */
    public static @NonNull String handleOf(int sandboxId) {
        return ControllerScope.handle(ControllerScope.KIND_SANDBOX, sandboxId);
    }

    /** @return the working folder volume's name of a sandbox */
    public static @NonNull String workVolumeOf(int sandboxId) {
        return handleOf(sandboxId) + "-work";
    }

    /** @return an app's sandboxes, oldest first, those being removed included */
    public static @NonNull List<Row> of(int appId) {
        return Models.get(SandboxModel.class).find().noCache().where(SandboxModel.INSTANCE_ID.eq(appId))
            .orderBy(SandboxModel.ID, SortOrder.ASC).all();
    }

    /** @return the app's sandbox of that id, null when there is none or it is another app's */
    public static @Nullable Row ownedBy(int appId, int sandboxId) {
        Row sandbox = Models.get(SandboxModel.class).findById(sandboxId);
        return sandbox != null && Integer.valueOf(appId).equals(sandbox.get(SandboxModel.INSTANCE_ID)) ? sandbox : null;
    }

    /** @return what a sandbox is charged against its app's task budget and its server: a task its memory and folder */
    public static int chargedMb(@NonNull Row sandbox) {
        SandboxTier tier = SandboxTiers.of(sandbox);
        // A tier this build does not know is charged as a task: it never hands back memory it may hold.
        return (tier == null ? SandboxTiers.TASK : tier).chargedMb(sandbox);
    }

    /** @return the sandbox as its app reads it now: a computer corrected from its guest when nothing uses it */
    public static @NonNull Row observed(@NonNull Row sandbox) {
        SandboxTier tier = SandboxTiers.of(sandbox);
        return tier == null ? sandbox : tier.observed(sandbox);
    }

    /**
     * Makes a task sandbox from what a make sent: its image and memory; a disk is a computer's alone.
     *
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED for a memory out of range or a disk asked, and as {@link #create}
     */
    static @NonNull Row makeTask(@NonNull Row app, @NonNull Map<?, ?> sent) {
        if (sent.get("disk_gb") != null) {
            throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_disk_on_task", null);
        }
        Object memory = sent.get("memory_mb");
        Integer memoryMb = null;
        if (memory != null) {
            SandboxLimits limits = SandboxLimits.fromSettings();
            Long whole = wholeIn(memory, SandboxLimits.MIN_MEMORY_MB, limits.memoryMb());
            if (whole == null) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED,
                    "sandbox_memory_range", Map.of("min", SandboxLimits.MIN_MEMORY_MB, "max", limits.memoryMb()));
            }
            memoryMb = whole.intValue();
        }
        return create(app, sent.get("image") instanceof String image ? image : null, memoryMb);
    }

    // -- making ----------------------------------------------------------------

    /**
     * Makes a sandbox for the app: its row within the app's budget and its server's memory, then its working folder
     * and its container, started, all under the app's lease.
     *
     * AIDEV-NOTE: the app's access row, the allowance, the move and the trash are read again UNDER the lease, from the
     * stored rows: a withdrawn key, a trash, a move or a withdrawn allowance landing while a make waited refuses it, and
     * one landing after waits for it (every destroyer takes the same lease, destroyAllOf) and then destroys what it
     * made. So a sandbox row always has its app's access row (SandboxKeys.holdsAccess).
     * @param image    the image as the app names it (SandboxBudget.resolve)
     * @param memoryMb the memory asked, null for the installation's or what the app's budget has left when that is less
     * @throws DomainRefusal SANDBOX_KEY_REFUSED, SANDBOXES_NOT_ALLOWED, SANDBOX_IMAGE_NOT_ALLOWED,
     *                       SANDBOX_INPUT_REFUSED, SANDBOX_BUDGET_REACHED, or SANDBOX_UNAVAILABLE when its server could
     *                       not make it
     */
    public static @NonNull Row create(@NonNull Row app, @Nullable String image, @Nullable Integer memoryMb) {
        int appId = app.get(InstanceModel.ID);
        return holdingApp(appId, MAKE_WAIT_SECONDS, () -> {
            if (!SandboxKeys.holdsAccess(appId)) {
                // Its key was withdrawn while this make waited, after the route admitted it.
                throw refused(HohenheimRefusalReason.SANDBOX_KEY_REFUSED, "sandbox_key_refused", null);
            }
            Row live = liveApp(appId);
            SandboxBudget budget = live == null ? null : SandboxBudget.of(live);
            if (budget == null || !SandboxTiers.TASK.allowedBy(budget)) {
                throw refused(HohenheimRefusalReason.SANDBOXES_NOT_ALLOWED, "sandboxes_not_allowed", null);
            }
            Microcopy moving = MoveWork.refusal(live);
            if (moving != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "the app is moving", moving);
            }
            String pinned = budget.resolve(image);
            if (pinned == null) {
                throw refused(HohenheimRefusalReason.SANDBOX_IMAGE_NOT_ALLOWED,
                    "sandbox_image_not_allowed", Map.of("image", image == null ? "" : image));
            }
            SandboxLimits limits = SandboxLimits.fromSettings();
            if (memoryMb != null && (memoryMb < SandboxLimits.MIN_MEMORY_MB || memoryMb > limits.memoryMb())) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_memory_range",
                    Map.of("min", SandboxLimits.MIN_MEMORY_MB, "max", limits.memoryMb()));
            }
            Integer serverId = live.get(InstanceModel.HOST_ID);
            if (serverId == null) {
                throw refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_no_server", null);
            }
            Row sandbox = book(appId, serverId, budget, pinned, memoryMb, limits);
            int sandboxId = sandbox.get(SandboxModel.ID);
            try {
                start(sandboxId, pinned, sandbox, limits);
            } catch (DomainRefusal refusedImage) {
                destroy(sandbox);
                throw refusedImage;
            } catch (IOException | RuntimeException failed) {
                // The daemon's words are the server log's; the app reads keyed words alone.
                Blast.log("SANDBOX: sandbox", sandboxId, "of app", appId, "did not start:",
                    HohenheimViolations.reasonOf(failed));
                destroy(sandbox);
                throw refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_start_failed", null);
            }
            sandbox.set(SandboxModel.STATE, SandboxModel.STATE_READY);
            sandbox.set(SandboxModel.LAST_USED_AT, Now.instant());
            return Models.get(SandboxModel.class).save(sandbox);
        });
    }

    /** Writes the sandbox's row within the app's budget; its caller holds the app's lease. */
    private static @NonNull Row book(int appId, int serverId, @NonNull SandboxBudget budget, @NonNull String pinned,
                                     @Nullable Integer memoryMb, @NonNull SandboxLimits limits) {
        List<Row> held = tasksOf(appId);
        int used = 0;
        for (Row other : held) {
            used += chargedMb(other);
        }
        int work = limits.workMb();
        // Unasked, a sandbox takes the installation's memory or what the budget has left beside its folder.
        int memory = memoryMb != null ? memoryMb : Math.min(limits.memoryMb(), budget.memoryMb() - used - work);
        if (held.size() >= budget.count() || memory < SandboxLimits.MIN_MEMORY_MB
                || used + memory + work > budget.memoryMb()) {
            throw refused(HohenheimRefusalReason.SANDBOX_BUDGET_REACHED, "sandbox_budget_reached",
                Map.of("count", held.size(), "max_count", budget.count(), "memory", used,
                    "max_memory", budget.memoryMb()));
        }
        Row row = new Row();
        row.set(SandboxModel.INSTANCE_ID, appId);
        row.set(SandboxModel.SERVER_ID, serverId);
        row.set(SandboxModel.RUNTIME, SandboxRuntimes.CONTAINER.token());
        row.set(SandboxModel.IMAGE, pinned);
        row.set(SandboxModel.MEMORY_MB, memory);
        row.set(SandboxModel.CPU_PERCENT, limits.cpuPercent());
        row.set(SandboxModel.PIDS, limits.pids());
        row.set(SandboxModel.WORK_MB, work);
        row.set(SandboxModel.STATE, SandboxModel.STATE_STARTING);
        row.set(SandboxModel.MEMORY_KILLS, 0);
        row.set(SandboxModel.LAST_USED_AT, Now.instant());
        row.set(SandboxModel.TIER, SandboxTiers.TASK.token());
        row.set(SandboxModel.NETWORK, SandboxNetworks.NONE.token());
        try {
            return Models.get(SandboxModel.class).save(row);
        } catch (Violations refused) {
            if (!InstanceCapacity.isCapacityRefusal(refused)) {
                // Any other refusal of the row is no word for the app: the operator reads it in the log.
                Blast.log("SANDBOX: the sandbox row of app", appId, "on server", serverId, "was refused:",
                    refused.getMessage());
                throw refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
            }
            // The server's memory has no room for it: the ledger's words name the server and its figures, which are
            // the operator's; the app reads how much it asked for alone.
            Blast.log("SANDBOX: no room on server", serverId, "for a sandbox of app", appId, ":", refused.getMessage());
            throw refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_no_room",
                Map.of("memory", memory + work));
        }
    }

    /**
     * Makes the working folder and the container of a booked sandbox, and starts it.
     *
     * AIDEV-NOTE: an image that declares a VOLUME is refused: the daemon gives each such path an anonymous volume on
     * the host's disk, outside the working folder's limit, even under a read-only root (measured on Daystrom with
     * redis:7-alpine, 2026-12-07).
     *
     * @throws DomainRefusal SANDBOX_IMAGE_NOT_ALLOWED for an image that declares a volume
     */
    private static void start(int sandboxId, @NonNull String pinned, @NonNull Row sandbox,
                              @NonNull SandboxLimits limits) throws IOException {
        SandboxRuntime runtime = runtimeOf(sandbox);
        DockerClient docker = dockerOf(sandbox);
        Map<String, String> labels = OwnerLabels.of(SandboxModel.MODEL_ID, sandboxId);
        docker.ensureImage(pinned, null);
        if (docker.inspectImage(pinned).get("Config") instanceof Map<?, ?> config
                && config.get("Volumes") instanceof Map<?, ?> volumes && !volumes.isEmpty()) {
            throw refused(HohenheimRefusalReason.SANDBOX_IMAGE_NOT_ALLOWED, "sandbox_image_declares_volume",
                Map.of("image", pinned));
        }
        docker.createTmpfsVolume(workVolumeOf(sandboxId), labels,
            ByteUnit.MEGABYTE.bytes(sandbox.get(SandboxModel.WORK_MB)), UID);
        Map<String, Object> hostConfig = new LinkedHashMap<>();
        // The working folder's pages are charged to the container's own memory (measured on Daystrom, 2026-12-07: a
        // full /work at a cap of the memory alone left no room to start even the kill). The cap is memory plus folder,
        // so a full folder still leaves the memory asked; /tmp shares the memory.
        hostConfig.put("Memory", ByteUnit.MEGABYTE.bytes(chargedMb(sandbox)));
        hostConfig.put("NanoCpus", sandbox.get(SandboxModel.CPU_PERCENT) * 10_000_000L);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", pinned);
        spec.put("Entrypoint", KEEPER);
        spec.put("Labels", labels);
        spec.put("HostConfig", hostConfig);
        ContainerHardening.Confinement confinement = new ContainerHardening.Confinement(UID, limits.tmpMb(),
            workVolumeOf(sandboxId), WORK_PATH);
        docker.createContainer(handleOf(sandboxId), spec, runtime.profile(confinement),
            ContainerHardening.ProcessCap.atMost(sandbox.get(SandboxModel.PIDS)));
        docker.startContainer(handleOf(sandboxId));
    }

    // -- one use at a time -----------------------------------------------------

    /**
     * A command as the app may run it: its words, a non-empty list of strings within the size limits, its deadline, at
     * most the installation's longest, and the user and directory it runs as and in, null for the tier's own.
     */
    public record Command(@NonNull List<String> words, long deadlineMs, @Nullable Integer user, @Nullable String cwd) {}

    /**
     * One command holding the sandbox's use lease until it is closed: a sandbox runs one command or moves one file at
     * a time.
     */
    public static final class Run implements SandboxRun {

        private final Row sandbox;
        private final List<String> command;
        private final long deadlineMs;
        private final Lease lease;

        private Run(@NonNull Row sandbox, @NonNull Command command, @NonNull Lease lease) {
            this.sandbox = sandbox;
            this.command = command.words();
            this.deadlineMs = command.deadlineMs();
            this.lease = lease;
        }

        /**
         * Runs the command, its output handed to {@code frames} as it arrives.
         *
         * @throws DomainRefusal SANDBOX_GONE when its container stopped (it is destroyed), SANDBOX_UNAVAILABLE when
         *                       its server could not run it or {@code frames} failed (its reader went away, or did
         *                       not read within its write bound), the command's processes ended first
         */
        public @NonNull ExecOutcome run(@NonNull ExecFrames frames) {
            int sandboxId = this.sandbox.get(SandboxModel.ID);
            DockerClient docker = dockerOf(this.sandbox);
            String handle = handleOf(sandboxId);
            FramedExec ran;
            try {
                ran = docker.execFramed(handle, this.command, null, null, this.deadlineMs, frames);
            } catch (DockerClient.ApiException refusedByDaemon) {
                throw goneOrUnavailable(this.sandbox, this.described(), refusedByDaemon);
            } catch (IOException failed) {
                // The answer's reader went away or the stream broke: the command must not outlive its lease.
                endEveryProcess(docker, this.sandbox);
                throw unavailable(this.sandbox, this.described(), failureOf(failed));
            }
            boolean memoryKilled = !ran.timedOut() && ran.exitCode() == 137 && countMemoryKill(docker, this.sandbox);
            // A command's processes end with it, also those it left in the background: the next command finds only
            // the keeper and /work, and no leftover holds the sandbox's processes or memory.
            boolean destroyed = !endEveryProcess(docker, this.sandbox);
            if (!destroyed) {
                touch(this.sandbox);
            }
            return new ExecOutcome(ran.exitCode(), ran.timedOut(), memoryKilled, destroyed);
        }

        @Override
        public boolean started() {
            return false;
        }

        /** @return what the run was, for the server log: never the command's words, which are the app's */
        private @NonNull String described() {
            return "a command of " + this.command.size() + " words";
        }

        @Override
        public void close() {
            this.lease.close();
        }
    }

    /**
     * Checks a command as the app sent it.
     *
     * @param command        the words: a list of strings, never one shell line
     * @param timeoutSeconds the time asked, a whole number of seconds; null for the installation's longest
     * @param user           the numeric uid to run as, null for the tier's own
     * @param cwd            the absolute directory to start in, null for the tier's own
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED for a command, time, user or directory of the wrong shape
     */
    public static @NonNull Command command(@Nullable Object command, @Nullable Object timeoutSeconds,
                                           @Nullable Object user, @Nullable Object cwd) {
        List<String> words = commandOf(command);
        SandboxLimits limits = SandboxLimits.fromSettings();
        long longest = limits.longestCommand().toMillis();
        long deadline = longest;
        if (timeoutSeconds != null) {
            Long asked = wholeIn(timeoutSeconds, 1, longest / 1000);
            if (asked == null) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_timeout_range",
                    Map.of("max", limits.longestCommand().toSeconds()));
            }
            deadline = asked * 1000L;
        }
        Integer uid = null;
        if (user != null) {
            Long whole = wholeIn(user, 0, Integer.MAX_VALUE);
            if (whole == null) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_user_shape", null);
            }
            uid = whole.intValue();
        }
        String directory = null;
        if (cwd != null) {
            if (!(cwd instanceof String text) || !text.startsWith("/") || text.length() > 4096
                    || text.indexOf('\0') >= 0) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_cwd_shape", null);
            }
            directory = text;
        }
        return new Command(words, deadline, uid, directory);
    }

    /**
     * Takes the sandbox's use lease for a checked command.
     *
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED for a user or directory, which a task's command never takes (it runs
     *                       as the sandbox's one user in its working folder), SANDBOX_BUSY while another command or
     *                       file runs, SANDBOX_GONE once it is being removed
     */
    public static @NonNull Run begin(@NonNull Row sandbox, @NonNull Command command) {
        if (command.user() != null || command.cwd() != null) {
            throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_task_user_cwd", null);
        }
        return new Run(sandbox, command, use(sandbox));
    }

    /** @return the command's words; refused unless a non-empty list of strings within the size limits */
    private static @NonNull List<String> commandOf(@Nullable Object command) {
        if (!(command instanceof List<?> raw) || raw.isEmpty() || raw.size() > MAX_COMMAND_WORDS) {
            throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_command_shape",
                Map.of("max", MAX_COMMAND_WORDS));
        }
        List<String> words = new ArrayList<>(raw.size());
        long chars = 0;
        for (Object word : raw) {
            if (!(word instanceof String text) || text.indexOf('\0') >= 0) {
                throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_command_shape",
                    Map.of("max", MAX_COMMAND_WORDS));
            }
            chars += text.length();
            words.add(text);
        }
        if (words.getFirst().isEmpty() || chars > MAX_COMMAND_CHARS) {
            throw refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_command_shape",
                Map.of("max", MAX_COMMAND_WORDS));
        }
        return List.copyOf(words);
    }

    /** @return the key of the sandbox's use lease, which one command or file move at a time holds */
    static @NonNull String useKey(@NonNull Row sandbox) {
        return USE_LEASES.key(sandbox.get(SandboxModel.ID));
    }

    /** @return the key of the app's lease, which every make and every destroyer of its sandboxes holds */
    static @NonNull String appKey(int appId) {
        return APP_LEASES.key(appId);
    }

    /** @return the sandbox's use lease; refused while another command or file holds it, or once it is being removed */
    static @NonNull Lease use(@NonNull Row sandbox) {
        Lease lease = leases().tryAcquire(USE_LEASES.key(sandbox.get(SandboxModel.ID)));
        if (lease == null) {
            throw refused(HohenheimRefusalReason.SANDBOX_BUSY, "sandbox_busy", null);
        }
        Row stored = Models.get(SandboxModel.class).find().noCache()
            .where(SandboxModel.ID.eq(sandbox.get(SandboxModel.ID))).first();
        if (stored == null || SandboxModel.STATE_REMOVING.equals(stored.get(SandboxModel.STATE))) {
            lease.close();
            throw refused(HohenheimRefusalReason.SANDBOX_GONE, "sandbox_gone", null);
        }
        return lease;
    }

    /**
     * Ends every process of the sandbox's user but the keeper; a sandbox where that fails is destroyed.
     *
     * AIDEV-NOTE: the kill is an exec, so it needs a free process slot: a sandbox whose processes fill its limit
     * (a fork bomb's leftovers) answers the exec with exit 128 and HTTP 200 ("unable to start container process",
     * measured on Daystrom and on darkshire 2026-12-07), never an error. The bomb's processes come and go as their
     * forks fail, so a slot frees within moments: the kill is tried as {@link KillTries} says, the one rule of every
     * command lane. Any other nonzero exit, or no start at all, counts as failed.
     *
     * @return whether the sandbox still stands
     */
    private static boolean endEveryProcess(@NonNull DockerClient docker, @NonNull Row sandbox) {
        String failure;
        try {
            DockerClient.ExecResult killed = KillTries.retry(
                    failed -> failed instanceof KillNotStarted ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
                .<DockerClient.ExecResult, IOException>run(() -> {
                    DockerClient.ExecResult result = docker.exec(handleOf(sandbox.get(SandboxModel.ID)), KILL_ALL,
                        List.of(), null, null, HOUSEKEEPING_MS);
                    if (result.exitCode() == EXEC_NOT_STARTED) {
                        throw new KillNotStarted();
                    }
                    return result;
                });
            if (killed.exitCode() == 0) {
                return true;
            }
            failure = "exit " + killed.exitCode();
        } catch (KillNotStarted notStarted) {
            failure = "exit " + EXEC_NOT_STARTED + " on every try: the daemon could not start the kill";
        } catch (IOException failed) {
            failure = HohenheimViolations.reasonOf(failed);
        }
        Blast.log("SANDBOX: the processes of sandbox", sandbox.get(SandboxModel.ID),
            "could not be ended, so it is destroyed:", failure);
        destroy(sandbox);
        return false;
    }

    /** A kill the daemon could not start in the sandbox, worth another try. */
    private static final class KillNotStarted extends IOException {
    }

    /**
     * Whether the sandbox's memory limit killed a process since the last count: its own cgroup's {@code oom_kill}
     * count against the one its row keeps while the container runs, else the stopped container's own state.
     *
     * AIDEV-NOTE: a memory kill may stop the container itself (seen on Daystrom 2026-12-07: the hog's command ended
     * 137 and the daemon refused the events read with HTTP 409 "is not running"). Its cgroup is gone then, so the
     * kill is read from {@code State.OOMKilled} before the destroy that follows removes the container; a 409 on the
     * events read is never "no kill". The daemon sets that flag for any kill in the container's life, so a stopped
     * container that lost a child to its limit earlier and then stopped for another reason reads as killed too.
     */
    private static boolean countMemoryKill(@NonNull DockerClient docker, @NonNull Row sandbox) {
        String handle = handleOf(sandbox.get(SandboxModel.ID));
        try {
            DockerClient.ExecResult events;
            try {
                events = docker.exec(handle, MEMORY_EVENTS, List.of(), null, null, HOUSEKEEPING_MS);
            } catch (DockerClient.ApiException refused) {
                if (!notRunning(refused)) {
                    throw refused;
                }
                return docker.inspectContainer(handle).get("State") instanceof Map<?, ?> state
                    && !Boolean.TRUE.equals(state.get("Running")) && Boolean.TRUE.equals(state.get("OOMKilled"));
            }
            int kills = 0;
            for (String line : events.stdout().split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length == 2 && parts[0].equals("oom_kill")) {
                    kills = Integer.parseInt(parts[1]);
                }
            }
            Integer known = sandbox.get(SandboxModel.MEMORY_KILLS);
            if (kills > (known == null ? 0 : known)) {
                // Its own column alone, and only while the sandbox stands: a destroy's state is never written over.
                Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(sandbox.get(SandboxModel.ID)))
                    .where(SandboxModel.STATE.eq(SandboxModel.STATE_READY))
                    .assign(SandboxModel.MEMORY_KILLS, kills).updateAll();
                sandbox.set(SandboxModel.MEMORY_KILLS, kills);
                return true;
            }
        } catch (IOException | NumberFormatException unread) {
            Blast.log("SANDBOX: the memory kills of sandbox", sandbox.get(SandboxModel.ID), "could not be read:",
                HohenheimViolations.reasonOf(unread));
        }
        return false;
    }

    /** @return whether the daemon refused because the sandbox's container exists but does not run */
    private static boolean notRunning(DockerClient.@NonNull ApiException refusedByDaemon) {
        return refusedByDaemon.status() == 409 && String.valueOf(refusedByDaemon.getMessage()).contains("not running");
    }

    // -- files -----------------------------------------------------------------

    /**
     * Puts one file into the working folder, owned by the sandbox's user; the folder it goes in must exist.
     *
     * AIDEV-NOTE: the use lease is taken BEFORE {@code body} reads the request, so a sandbox holds one body at a time
     * and a request that finds it busy reads none.
     *
     * @param path its path inside the working folder ({@code data/in.csv})
     * @param body reads the file as the app sends it, within the file limit
     * @throws DomainRefusal SANDBOX_PATH_REFUSED, SANDBOX_BUSY, SANDBOX_GONE, SANDBOX_FILE_MISSING when its folder is
     *                       missing, SANDBOX_FILE_TOO_LARGE when the working folder has no room for it, or what
     *                       {@code body} refuses
     * @return its size in bytes
     */
    public static long put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body) {
        String[] placed = pathOf(path);
        DockerClient.ExecResult wrote;
        long size;
        try (Lease ignored = use(sandbox)) {
            byte[] bytes = body.get();
            size = bytes.length;
            wrote = dockerOf(sandbox).execWithStdin(handleOf(sandbox.get(SandboxModel.ID)),
                List.of(SHELL, "-c", PUT_SCRIPT, PUT_NAME, String.valueOf(size), placed[0], placed[1]), List.of(),
                new ByteArrayInputStream(bytes));
        } catch (DockerClient.ApiException refusedByDaemon) {
            throw goneOrUnavailable(sandbox, "a file put", refusedByDaemon);
        } catch (IOException failed) {
            throw unavailable(sandbox, "a file put", failureOf(failed));
        }
        switch (wrote.exitCode()) {
            case 0 -> {
            }
            case 3 -> throw refused(HohenheimRefusalReason.SANDBOX_FILE_MISSING, "sandbox_folder_missing",
                Map.of("path", path == null ? "" : path));
            case 4 -> throw refused(HohenheimRefusalReason.SANDBOX_PATH_REFUSED, "sandbox_not_a_file",
                Map.of("path", path == null ? "" : path));
            case 5 -> throw refused(HohenheimRefusalReason.SANDBOX_FILE_TOO_LARGE, "sandbox_work_full", null);
            // The script's errors name the app's path, which is the app's: the log says the exit alone.
            default -> throw unavailable(sandbox, "a file put", "the put script exited " + wrote.exitCode());
        }
        touch(sandbox);
        return size;
    }

    /**
     * Copies one regular file of the working folder to {@code into}, refused past the file limit.
     *
     * @return its size in bytes
     * @throws DomainRefusal SANDBOX_PATH_REFUSED (a link, folder or special file too), SANDBOX_BUSY, SANDBOX_GONE,
     *                       SANDBOX_FILE_MISSING, SANDBOX_FILE_TOO_LARGE
     */
    public static long get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into) {
        String[] placed = pathOf(path);
        long limit = SandboxLimits.fromSettings().fileBytes();
        DockerClient docker = dockerOf(sandbox);
        long[] size = {0};
        FramedExec ran;
        try (Lease ignored = use(sandbox); OutputStream out = Files.newOutputStream(into)) {
            long[] errors = {0};
            ran = docker.execFramed(handleOf(sandbox.get(SandboxModel.ID)),
                List.of(SHELL, "-c", GET_SCRIPT, GET_NAME, String.valueOf(limit), placed[0], placed[1]), null, null,
                SandboxLimits.fromSettings().longestCommand().toMillis(), (stderr, data) -> {
                    if (stderr) {
                        errors[0] += data.length;
                        return;
                    }
                    size[0] += data.length;
                    if (size[0] > limit) {
                        throw new TooLarge();
                    }
                    out.write(data);
                });
            if (ran.timedOut() || ran.exitCode() != 0 && ran.exitCode() != 3 && ran.exitCode() != 4) {
                // A file the sandbox swapped for a pipe, or a script that failed: what it left is ended.
                endEveryProcess(docker, sandbox);
                // Its errors name the app's path, which is the app's: the log says the exit and their size alone.
                throw unavailable(sandbox, "a file get", "the get script " + (ran.timedOut() ? "timed out"
                    : "exited " + ran.exitCode()) + " with " + errors[0] + " bytes of errors");
            }
        } catch (TooLarge tooLarge) {
            endEveryProcess(docker, sandbox);
            throw refused(HohenheimRefusalReason.SANDBOX_FILE_TOO_LARGE, "sandbox_file_too_large",
                Map.of("bytes", limit));
        } catch (DockerClient.ApiException refusedByDaemon) {
            throw goneOrUnavailable(sandbox, "a file get", refusedByDaemon);
        } catch (IOException failed) {
            throw unavailable(sandbox, "a file get", failureOf(failed));
        }
        if (ran.exitCode() == 3) {
            throw refused(HohenheimRefusalReason.SANDBOX_FILE_MISSING, "sandbox_file_missing",
                Map.of("path", path == null ? "" : path));
        }
        if (ran.exitCode() == 4) {
            throw refused(HohenheimRefusalReason.SANDBOX_PATH_REFUSED, "sandbox_not_a_file",
                Map.of("path", path == null ? "" : path));
        }
        touch(sandbox);
        return size[0];
    }

    /** A file out that passed the file limit while it was read. */
    private static final class TooLarge extends IOException {
        TooLarge() {
            super("the file is larger than the file limit");
        }
    }

    /**
     * The folder and name of a path inside the working folder.
     *
     * AIDEV-NOTE: textual and strict: no absolute path, no empty, {@code .} or {@code ..} segment, no NUL, so the path
     * names a place under /work before any link. The put and get scripts then resolve it inside the sandbox as its own
     * user and refuse what resolves outside /work.
     *
     * @return the absolute folder and the file's name
     */
    static @NonNull String[] pathOf(@Nullable String path) {
        String relative = path == null ? "" : path;
        boolean shaped = !relative.isEmpty() && relative.length() <= 1024 && !relative.startsWith("/")
            && relative.indexOf('\0') < 0;
        String[] segments = relative.split("/", -1);
        for (String segment : segments) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                shaped = false;
            }
        }
        if (!shaped) {
            throw refused(HohenheimRefusalReason.SANDBOX_PATH_REFUSED, "sandbox_path_refused",
                Map.of("path", relative));
        }
        int slash = relative.lastIndexOf('/');
        String folder = slash < 0 ? WORK_PATH : WORK_PATH + "/" + relative.substring(0, slash);
        return new String[] {folder, relative.substring(slash + 1)};
    }

    // -- destroying ------------------------------------------------------------

    /**
     * Destroys a sandbox the way its tier removes one: what the app's DELETE and an operator's destroy do.
     *
     * @return whether it is gone
     */
    public static boolean destroy(@NonNull Row sandbox) {
        return SandboxTiers.require(sandbox).destroy(sandbox);
    }

    /**
     * Destroys a task sandbox: it is marked as being removed, its container and working folder go where its server
     * answers, and only then its row, which hands its memory back. One its server could not remove now stays marked,
     * still charged, for the sweep to remove again.
     *
     * @return whether it is gone
     */
    static boolean destroyTask(@NonNull Row sandbox) {
        int sandboxId = sandbox.get(SandboxModel.ID);
        if (!SandboxModel.STATE_REMOVING.equals(sandbox.get(SandboxModel.STATE))) {
            sandbox.set(SandboxModel.STATE, SandboxModel.STATE_REMOVING);
            Models.get(SandboxModel.class).save(sandbox);
        }
        try {
            DockerClient docker = dockerOf(sandbox);
            OwnerLabels.removeIfOwnedBy(docker, handleOf(sandboxId), SandboxModel.MODEL_ID, sandboxId, true);
            removeOwnedVolume(docker, workVolumeOf(sandboxId), sandboxId);
        } catch (IOException | RuntimeException unreached) {
            Blast.log("SANDBOX: sandbox", sandboxId, "stays being removed until its server answers:",
                HohenheimViolations.reasonOf(unreached));
            return false;
        }
        Models.get(SandboxModel.class).delete(sandbox);
        return true;
    }

    /**
     * Ends every sandbox of an app as its tier ends one for a withdrawal or a move: a task is destroyed, a command
     * running in it included, a computer stopped (its disk stays; only a delete or purge of the app removes it). All
     * under the app's lease. An app without an access row has none, so it takes no lease and waits for nothing.
     *
     * @return whether nothing of them runs any more; a sandbox of a tier this build does not know counts as running
     * @throws DomainRefusal SANDBOX_UNAVAILABLE when a make of the app held its lease past the wait
     */
    public static boolean destroyAllOf(int appId) {
        // As the system: its caller (an operator's destroy or move) acts on the app, never on its sandboxes' rows.
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES,
            () -> !SandboxKeys.holdsAccess(appId) || holdingApp(appId, DESTROY_WAIT_SECONDS, () -> {
                boolean gone = true;
                for (Row sandbox : of(appId)) {
                    SandboxTier tier = SandboxTiers.of(sandbox);
                    gone &= tier != null && tier.withdrawn(sandbox);
                }
                return gone;
            }));
    }

    /**
     * Ends every sandbox on a server as {@link #destroyAllOf} does: what its delete does first.
     *
     * @return whether no sandbox row names the server any more
     */
    public static boolean destroyAllOn(int serverId) {
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> {
            for (Row sandbox : onServer(serverId)) {
                SandboxTier tier = SandboxTiers.of(sandbox);
                if (tier != null) {
                    tier.withdrawn(sandbox);
                }
            }
            return onServer(serverId).isEmpty();
        });
    }

    private static @NonNull List<Row> onServer(int serverId) {
        return Models.get(SandboxModel.class).find().noCache().where(SandboxModel.SERVER_ID.eq(serverId)).all();
    }

    /** @return an app's task sandboxes, oldest first, those being removed included */
    static @NonNull List<Row> tasksOf(int appId) {
        return of(appId).stream().filter(row -> SandboxTiers.of(row) == SandboxTiers.TASK).toList();
    }

    /**
     * Runs {@code work} holding the app's lease, which every make and every destroyer of its sandboxes takes.
     *
     * @throws DomainRefusal SANDBOX_UNAVAILABLE when another holder kept it past {@code waitSeconds}
     */
    static <T> T holdingApp(int appId, int waitSeconds, @NonNull Supplier<T> work) {
        Lease lease = leases().acquireReentrant(appKey(appId), waitSeconds);
        if (lease == null) {
            throw refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_app_busy", null);
        }
        try (lease) {
            return work.get();
        }
    }

    /** @return the app's row as stored now, null once it is trashed or gone */
    static @Nullable Row liveApp(int appId) {
        return Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(appId)).first();
    }

    private static void removeOwnedVolume(@NonNull DockerClient docker, @NonNull String name, int sandboxId)
            throws IOException {
        Map<String, Object> volume;
        try {
            volume = docker.inspectVolume(name);
        } catch (DockerClient.ApiException absent) {
            if (absent.status() == 404) {
                return;
            }
            throw absent;
        }
        if (OwnerLabels.matches(OwnerLabels.parse(volume.get("Labels") instanceof Map<?, ?> labels ? labels : null),
                SandboxModel.MODEL_ID, sandboxId)) {
            docker.removeVolume(name, true);
        }
    }

    // -- the sweep -------------------------------------------------------------

    /**
     * Sweeps every sandbox by its tier's own rule (SandboxTier.sweep): each tier is handed its own rows, an empty list
     * when it has none (a tier also sweeps what no row names, such as a computer a make cut short). A row of a tier
     * this build does not know is left alone: never served, never removed.
     *
     * @return how many sandboxes, containers and folders the tiers removed or stopped
     */
    public static int sweep() {
        Map<SandboxTier, List<Row>> byTier = new LinkedHashMap<>();
        SandboxTiers.all().forEach(tier -> byTier.put(tier, new ArrayList<>()));
        for (Row sandbox : Models.get(SandboxModel.class).find().noCache().all()) {
            SandboxTier tier = SandboxTiers.of(sandbox);
            if (tier == null) {
                Blast.log("SANDBOX: sandbox", sandbox.get(SandboxModel.ID), "names the tier",
                    sandbox.get(SandboxModel.TIER), "which this build does not know; it is left alone");
                continue;
            }
            byTier.computeIfAbsent(tier, ignored -> new ArrayList<>()).add(sandbox);
        }
        int removed = 0;
        for (Map.Entry<SandboxTier, List<Row>> rows : byTier.entrySet()) {
            // One tier's failure is said in the log and never keeps the next tier from its sweep.
            try {
                removed += rows.getKey().sweep(rows.getValue());
            } catch (RuntimeException failed) {
                Blast.log("SANDBOX: the sweep of tier", rows.getKey().token(), "failed:",
                    HohenheimViolations.reasonOf(failed));
            }
        }
        return removed;
    }

    /**
     * Destroys every task sandbox unused longer than the installation's idle time, every row whose container stopped
     * or never came, removes again every one being removed, and removes every sandbox container or working folder of
     * this controller no row names any more.
     *
     * AIDEV-NOTE: the servers are walked only while the installation lists sandbox images or a task row exists: an
     * installation that never used sandboxes pays the one read of the rows, never a call to a daemon.
     *
     * @param stored every task row
     * @return how many sandboxes, containers and folders it removed
     */
    static int sweepTasks(@NonNull List<Row> stored) {
        int removed = 0;
        Instant idleBefore = Now.instant().minus(SandboxLimits.fromSettings().idle());
        Instant startedBefore = Now.instant().minus(START_GRACE);
        Map<Integer, Row> rows = new HashMap<>();
        for (Row sandbox : stored) {
            int sandboxId = sandbox.get(SandboxModel.ID);
            Instant used = sandbox.get(SandboxModel.LAST_USED_AT);
            Object state = sandbox.get(SandboxModel.STATE);
            boolean starting = SandboxModel.STATE_STARTING.equals(state);
            boolean removing = SandboxModel.STATE_REMOVING.equals(state);
            boolean idle = !starting && (used == null || used.isBefore(idleBefore));
            boolean stuck = starting && (used == null || used.isBefore(startedBefore));
            if ((removing || idle || stuck || runtimeOrNull(sandbox) == null) && destroyUnlessInUse(sandbox)) {
                removed++;
            } else {
                rows.put(sandboxId, sandbox);
            }
        }
        if (stored.isEmpty() && SandboxBudget.installationImages().isEmpty()) {
            return removed;
        }
        for (String server : new HostService().dockerNames()) {
            removed += sweepServer(server, rows);
        }
        return removed;
    }

    /** Destroys a sandbox no command or file is using; one in use, or one its server keeps, is left for later. */
    private static boolean destroyUnlessInUse(@NonNull Row sandbox) {
        Lease lease = leases().tryAcquire(USE_LEASES.key(sandbox.get(SandboxModel.ID)));
        if (lease == null) {
            return false;
        }
        try (lease) {
            return destroyTask(sandbox);
        }
    }

    /** The containers and folders of one server: an orphan goes, a stopped sandbox's row goes with its container. */
    private static int sweepServer(@NonNull String server, @NonNull Map<Integer, Row> rows) {
        int removed = 0;
        try {
            DockerClient docker = new HostService().clientFor(server);
            String prefix = ControllerScope.kindPrefix(ControllerScope.KIND_SANDBOX);
            Set<Integer> seen = new HashSet<>();
            for (Object listed : docker.listContainers(true)) {
                if (!(listed instanceof Map<?, ?> container)) {
                    continue;
                }
                String name = DockerReconciler.containerSummaryName(container);
                OwnerLabels.Owner owner = OwnerLabels.parse(container.get("Labels") instanceof Map<?, ?> labels
                    ? labels : null);
                Integer sandboxId = sandboxIdOf(owner);
                if (name == null || !name.startsWith(prefix) || sandboxId == null) {
                    continue;
                }
                seen.add(sandboxId);
                Row row = rows.get(sandboxId);
                boolean running = "running".equals(container.get("State"));
                if (row == null && Models.get(SandboxModel.class).findById(sandboxId) == null) {
                    OwnerLabels.removeIfOwnedBy(docker, name, SandboxModel.MODEL_ID, sandboxId, true);
                    removeOwnedVolume(docker, workVolumeOf(sandboxId), sandboxId);
                    removed++;
                } else if (row != null && !running && SandboxModel.STATE_READY.equals(row.get(SandboxModel.STATE))
                        && destroyUnlessInUse(row)) {
                    rows.remove(sandboxId);
                    removed++;
                }
            }
            // A ready sandbox of this server whose container is gone (a restart lost it, or someone removed it).
            for (Row row : List.copyOf(rows.values())) {
                int sandboxId = row.get(SandboxModel.ID);
                if (!seen.contains(sandboxId) && SandboxModel.STATE_READY.equals(row.get(SandboxModel.STATE))
                        && server.equals(HostModel.nameOf(row.get(SandboxModel.SERVER_ID)))
                        && destroyUnlessInUse(row)) {
                    rows.remove(sandboxId);
                    removed++;
                }
            }
            for (Object listed : docker.listVolumes()) {
                if (!(listed instanceof Map<?, ?> volume) || !(volume.get("Name") instanceof String name)) {
                    continue;
                }
                Integer sandboxId = sandboxIdOf(OwnerLabels.parse(volume.get("Labels") instanceof Map<?, ?> labels
                    ? labels : null));
                if (sandboxId != null && !rows.containsKey(sandboxId) && name.equals(workVolumeOf(sandboxId))
                        && Models.get(SandboxModel.class).findById(sandboxId) == null) {
                    docker.removeVolume(name, true);
                    removed++;
                }
            }
        } catch (IOException | RuntimeException unreached) {
            Blast.log("SANDBOX: the sweep could not read server", server, ":", HohenheimViolations.reasonOf(unreached));
        }
        return removed;
    }

    /** @return the sandbox id a THIS-controller owner claim names, null for any other owner */
    private static @Nullable Integer sandboxIdOf(OwnerLabels.@Nullable Owner owner) {
        if (!OwnerLabels.isOurs(owner) || !SandboxModel.MODEL_ID.equals(owner.model())) {
            return null;
        }
        try {
            return Integer.valueOf(owner.id());
        } catch (NumberFormatException notARecordId) {
            return null;
        }
    }

    // -- helpers ---------------------------------------------------------------

    /**
     * Stamps the sandbox's last use: its own column alone, and only while it stands, so a destroy that set it removing
     * (a DELETE beside a running command) is never written over, nor its row put back once deleted.
     */
    static void touch(@NonNull Row sandbox) {
        Instant now = Now.instant();
        Models.get(SandboxModel.class).find().where(SandboxModel.ID.eq(sandbox.get(SandboxModel.ID)))
            .where(SandboxModel.STATE.eq(SandboxModel.STATE_READY))
            .assign(SandboxModel.LAST_USED_AT, now).updateAll();
        sandbox.set(SandboxModel.LAST_USED_AT, now);
    }

    private static @NonNull DockerClient dockerOf(@NonNull Row sandbox) {
        return new HostService().clientFor(HostModel.nameOf(sandbox.get(SandboxModel.SERVER_ID)));
    }

    private static @Nullable SandboxRuntime runtimeOrNull(@NonNull Row sandbox) {
        return SandboxRuntimes.get(sandbox.get(SandboxModel.RUNTIME));
    }

    /** @throws IllegalStateException for a runtime this build does not know: such a sandbox is never run */
    private static @NonNull SandboxRuntime runtimeOf(@NonNull Row sandbox) {
        SandboxRuntime runtime = runtimeOrNull(sandbox);
        if (runtime == null) {
            throw new IllegalStateException("sandbox " + sandbox.get(SandboxModel.ID) + " names the runtime '"
                + sandbox.get(SandboxModel.RUNTIME) + "', which this build does not know");
        }
        return runtime;
    }

    static @NonNull Leases leases() {
        return Leases.of(Models.get(SandboxModel.class).getResolvedDatasource());
    }

    /** A container the daemon no longer runs is a sandbox gone: it is destroyed and said so. */
    private static @NonNull DomainRefusal goneOrUnavailable(@NonNull Row sandbox, @NonNull String during,
                                                            DockerClient.@NonNull ApiException refusedByDaemon) {
        if (refusedByDaemon.status() == 404 || notRunning(refusedByDaemon)) {
            destroy(sandbox);
            return refused(HohenheimRefusalReason.SANDBOX_GONE, "sandbox_gone", null);
        }
        return unavailable(sandbox, during, failureOf(refusedByDaemon));
    }

    /**
     * AIDEV-NOTE: the log never holds the daemon's words for an exec: they may echo the app's command or path, which
     * are the app's; it says the sandbox, what ran and the failure's kind.
     *
     * @param during  what ran, in words naming none of the app's text
     * @param failure what failed, in words naming none of the app's text
     * @return the keyed refusal the app reads; what failed goes to the server log alone
     */
    private static @NonNull DomainRefusal unavailable(@NonNull Row sandbox, @NonNull String during,
                                                      @NonNull String failure) {
        Blast.log("SANDBOX: sandbox", sandbox.get(SandboxModel.ID), "could not be served during", during, ":",
            failure);
        return refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
    }

    /** @return a failure's kind for the log: the daemon's HTTP status, else its class, never its message */
    private static @NonNull String failureOf(@NonNull IOException failed) {
        return failed instanceof DockerClient.ApiException byDaemon ? "the daemon answered HTTP " + byDaemon.status()
            : failed.getClass().getSimpleName();
    }

    /**
     * A number of the API as a whole number in range, never narrowed: a fraction, a number past the range or past a
     * long (one that {@code intValue()} would wrap), and anything but a JSON number are null.
     */
    static @Nullable Long wholeIn(@Nullable Object raw, long min, long max) {
        if (!(raw instanceof Number)) {
            return null;
        }
        PrimitiveCoercion.Result<Long> whole = PrimitiveCoercion.toLong(raw, PrimitiveCoercion.NumberRule.EXACT_VALUE,
            PrimitiveCoercion.TextRule.RAW);
        Long value = whole.ok() ? whole.value() : null;
        return value != null && value >= min && value <= max ? value : null;
    }

    /** @return a refusal for {@code reason} in the words of {@code key}, its arguments filled in */
    static @NonNull DomainRefusal refused(@NonNull HohenheimRefusalReason reason, @NonNull String key,
                                          @Nullable Map<String, ?> arguments) {
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(key);
        if (arguments != null) {
            for (Map.Entry<String, ?> argument : arguments.entrySet()) {
                words = argument.getValue() instanceof Number number ? words.withArg(argument.getKey(), number)
                    : words.withArg(argument.getKey(), String.valueOf(argument.getValue()));
            }
        }
        return new DomainRefusal(reason, key, words);
    }
}
