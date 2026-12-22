package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusConsoleOperation;
import be.elevenways.hohenheim.server.incus.IncusWebSocket;
import be.elevenways.hohenheim.server.util.Watchdog;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * The app command lane of {@link IncusInstanceRuntime} ({@link GuestCommandSupport}) for a system container: each
 * command runs in a control group of its own inside the guest, capped in processes and killed whole at its end or
 * deadline, as its user with that user's groups from the guest's own database; a guest that cannot give it such a
 * group or switch to its user does not run it ({@link GuestCannotHold}).
 *
 * AIDEV-NOTE: measured on daystrom 2026-12-07 (Incus 7.3, debian/13): neither exec mode of the daemon ends what a
 * command leaves behind. A record-output exec leaves every background child running; a websocket exec kills the
 * command's process group when it exits, but a child that called setsid survives; every exec lands in one shared
 * {@code /.lxc} group. So the command is started behind a wrapper that waits on its standard input, a root exec moves
 * that waiting wrapper into {@code /sys/fs/cgroup/hohenheim.exec/<token>} (found by its marker word), and only then
 * is it told to go: nothing it starts can be outside that group, setsid, double forks and an emptied environment
 * included, and {@code cgroup.kill} ends them all at once, a fork bomb's too.
 *
 * AIDEV-NOTE: FAILS CLOSED. The group's pids.max is the caller's cap ({@link GuestCommandSupport.GuestCommand#processes}),
 * lowered to three quarters of the guest's own {@code limits.processes} when it has one, so a bomb at its cap leaves
 * room for the guest's services and the root exec that ends it (measured: 20 of 20 execs answered beside a bomb held
 * at 150 of 200; without the inner cap some failed "Failed to retrieve PID of executing child process"). That cap
 * needs cgroup v2 with the pids controller enabled below the guest's root and a writable /sys/fs/cgroup: a systemd
 * guest has it (its init sits in init.scope); an openrc one cannot (alpine/3.22: init stays in the root, so enabling it
 * answers "Resource busy"), nor can a cgroup v1 or read-only one, nor a guest without /bin/sh. Such a guest is refused
 * with {@link GuestCannotHold} and the command never runs: the wrapper is told to go only after its group holds it.
 * Root inside the guest can leave the group; the guest is the app's own, so this ends what a command starts, it walls
 * nothing off.
 *
 * AIDEV-NOTE: the exec runs as root, and the wrapper becomes the command's user only after its go, through setpriv
 * with --init-groups (the groups /etc/group gives that user, root's own included) where the guest's passwd names the
 * uid, else --clear-groups; the daemon's own user switch sets no supplementary group at all (measured on daystrom
 * 2026-12-08, Incus 7.3, debian/13: "incus exec --user 1000" ran with groups=1000 alone, HOME unset, in /). So a member
 * of a shared folder's group (SharedFolders.guestGroupName) writes in it from a command. HOME and USER come from that
 * passwd entry unless the caller sets them, and are unset for a uid it does not name; a command given no directory
 * starts in that HOME (root's: /root, as the daemon's own start), else in /.
 *
 * AIDEV-NOTE: output is read from two sockets by two blocking threads into one small queue, which the CALLING thread
 * drains into the sink: the sink sees one thread (the sandbox's streamed answer writes on its request's own thread)
 * and a slow sink holds the readers, so the daemon stops reading the command's pipes and nothing piles up in memory.
 * A sink is never trusted to return: the deadline kills the group from the watchdog's side whatever the sink does, and
 * a sink call that outlasts the write bound ({@link ExecWriteBound}, the Docker lane's) kills it too and interrupts the
 * caller. Every thread the lane starts has ended when {@link #run} returns or throws.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusCommandLane {

    /** The first word of the wrapper's marker; the token after it is the command's own. */
    static final String MARKER = "hohenheim-exec-";

    /** The control group under the guest's own root that holds one group per running command. */
    static final String GROUPS = "/sys/fs/cgroup/hohenheim.exec";

    /** What the wrapper reads on its standard input before it runs the command. */
    private static final byte[] GO = "go\n".getBytes(StandardCharsets.US_ASCII);

    /**
     * Waits for its go, then becomes its user and enters the asked directory and becomes the command: {@code $0} is
     * the marker, {@code $1} the directory (empty for the user's home), {@code $2} the uid, {@code $3} the names of HOME
     * and USER where the caller sets them, the rest the command's words.
     *
     * AIDEV-NOTE: root (uid 0) needs neither setpriv nor getent: on a guest without them it runs as it did before the
     * wrapper switched users (the daemon's own root, HOME and USER as the daemon set them, no extra groups); CONTAIN
     * refuses only another user there.
     */
    static final String WRAPPER = "read -r go && [ \"$go\" = go ] || exit 125\n"
        + "d=$1; u=$2; k=\" $3 \"; shift 3\n"
        + "s='if [ -n \"$1\" ]; then cd -- \"$1\" || exit 126; else cd -- \"${HOME:-/}\" 2>/dev/null || cd /; fi;"
        + " shift; exec \"$@\"'\n"
        + "if e=$(getent passwd \"$u\" 2>/dev/null); then\n"
        + "  h=${e#*:*:*:*:*:}\n"
        + "  case \"$k\" in *\" HOME \"*) ;; *) HOME=${h%%:*}; export HOME ;; esac\n"
        + "  case \"$k\" in *\" USER \"*) ;; *) USER=${e%%:*}; export USER ;; esac\n"
        + "  g=--init-groups\n"
        + "elif [ \"$u\" = 0 ]; then\n"
        + "  g=--keep-groups\n"
        + "else\n"
        + "  case \"$k\" in *\" HOME \"*) ;; *) unset HOME ;; esac\n"
        + "  case \"$k\" in *\" USER \"*) ;; *) unset USER ;; esac\n"
        + "  g=--clear-groups\n"
        + "fi\n"
        + "if [ \"$u\" = 0 ] && ! command -v setpriv >/dev/null 2>&1; then\n"
        + "  exec /bin/sh -c \"$s\" \"$0\" \"$d\" \"$@\"\n"
        + "fi\n"
        + "exec setpriv --reuid=\"$u\" --regid=\"$u\" \"$g\" -- /bin/sh -c \"$s\" \"$0\" \"$d\" \"$@\"\n";

    /** The variables the wrapper sets from the guest's passwd unless the caller's own environment sets them. */
    private static final List<String> FROM_PASSWD = List.of("HOME", "USER");

    /**
     * Makes the command's group ({@code $1} the token) capped at {@code $2} processes, or three quarters of the guest's
     * own limit when lower, removes the empty groups of commands no longer running, and moves the process carrying the
     * marker into it. Exit 3: the guest cannot hold a command's limits; 4: no such process yet; 6: the guest has no
     * setpriv or getent to run the command as its user {@code $3}, never for root (WRAPPER).
     */
    static final String CONTAIN = "[ \"$3\" = 0 ] || { command -v setpriv >/dev/null 2>&1"
        + " && command -v getent >/dev/null 2>&1; } || exit 6\n"
        + "r=" + GROUPS + "\n"
        + "c=$r/$1\n"
        + "[ -f /sys/fs/cgroup/cgroup.controllers ] || exit 3\n"
        + "[ -d \"$r\" ] || mkdir \"$r\" 2>/dev/null || exit 3\n"
        + "case \" $(cat \"$r/cgroup.subtree_control\" 2>/dev/null) \" in *\" pids \"*) ;;"
        + " *) echo +pids > \"$r/cgroup.subtree_control\" 2>/dev/null"
        + " || { rmdir \"$r\" 2>/dev/null; exit 3; } ;; esac\n"
        + "all=$(for d in /proc/[0-9]*; do printf '%s %s \\n' \"${d#/proc/}\""
        + " \"$(tr '\\0\\n' '  ' < \"$d/cmdline\" 2>/dev/null)\"; done)\n"
        + "for g in \"$r\"/*/; do\n"
        + "  [ -d \"$g\" ] || continue\n"
        + "  t=${g%/}; t=${t##*/}\n"
        + "  case \"$all\" in *\" " + MARKER + "$t \"*) continue ;; esac\n"
        + "  rmdir \"$g\" 2>/dev/null\n"
        + "done\n"
        + "[ -d \"$c\" ] || mkdir \"$c\" 2>/dev/null || exit 3\n"
        + "[ -f \"$c/pids.max\" ] && [ -f \"$c/cgroup.kill\" ] || { rmdir \"$c\"; exit 3; }\n"
        + "n=$2\n"
        + "p=$(cat /sys/fs/cgroup/pids.max 2>/dev/null)\n"
        + "case \"$p\" in ''|max|*[!0-9]*) ;; *) [ $((p * 3 / 4)) -lt \"$n\" ] && n=$((p * 3 / 4)) ;; esac\n"
        + "echo \"$n\" > \"$c/pids.max\" || { rmdir \"$c\"; exit 3; }\n"
        + "pid=$(printf '%s\\n' \"$all\" | while read -r p a; do\n"
        + "  case \" $a\" in *\" " + MARKER + "$1 \"*) echo \"$p\"; break ;; esac\n"
        + "done)\n"
        + "[ -n \"$pid\" ] || exit 4\n"
        + "echo \"$pid\" > \"$c/cgroup.procs\" || exit 3\n"
        + "exit 0\n";

    /** Kills everything in the command's group and removes it. Exit 5: it still holds a process. */
    static final String RELEASE = "c=" + GROUPS + "/$1\n"
        + "[ -d \"$c\" ] || exit 0\n"
        + "echo 1 > \"$c/cgroup.kill\" 2>/dev/null\n"
        + "rmdir \"$c\" 2>/dev/null && exit 0\n"
        + "exit 5\n";

    private static final int CANNOT_HOLD = 3;
    private static final int CANNOT_SWITCH_USER = 6;
    private static final int NOT_FOUND_YET = 4;
    private static final int STILL_HELD = 5;

    /** What the daemon answers when the guest has no /bin/sh to run a script with: not found, or not runnable. */
    private static final List<Integer> NO_SHELL = List.of(126, 127);

    /** The longest one housekeeping exec (contain, release) may take. */
    private static final long HOUSEKEEPING_MS = 10_000;

    /** How often the waiting wrapper is looked for, a tenth of a second apart: it starts within moments. */
    private static final int FIND_TRIES = 50;
    private static final Backoff FIND_AGAIN = Backoff.fixed(Duration.ofMillis(100));

    /** The pieces read ahead of the sink at most. */
    private static final int READ_AHEAD = 16;

    /** How often a helper thread that cannot queue its piece looks whether the command was given up. */
    private static final long OFFER_MS = 100;

    /** How long the end of a call waits for its helper threads, past the daemon's own answer time. */
    private static final long HELPERS_MS = HOUSEKEEPING_MS + IncusClient.DEFAULT_TIMEOUT_MS;

    private static final JobRunner READERS = JobRunner.createProcessGlobal("incus-command-output");

    private final @NonNull IncusClient incus;
    private final @NonNull IncusGuestLane guest;
    private final @NonNull IncusWorkloadType type;

    IncusCommandLane(@NonNull IncusClient incus, @NonNull IncusGuestLane guest, @NonNull IncusWorkloadType type) {
        this.incus = incus;
        this.guest = guest;
        this.type = type;
    }

    /** {@link GuestCommandSupport#runCommand}. */
    @NonNull FramedExec run(@NonNull InstanceSpec spec, GuestCommandSupport.@NonNull GuestCommand command,
                            @NonNull ExecFrames frames) throws IOException {
        String handle = spec.handle();
        if (this.type != IncusWorkloadType.CONTAINER) {
            throw new IOException("REFUSED to run an app's command in '" + handle + "': the command lane ends a"
                + " command's processes through the control groups of a system container, and a "
                + this.type.apiType() + " has none it was measured on");
        }
        this.guest.requireReachable(spec, "a command");
        String token = SecureTokens.randomToken(12);
        List<String> argv = new ArrayList<>(List.of("/bin/sh", "-c", WRAPPER, MARKER + token,
            command.cwd() == null ? "" : command.cwd(), String.valueOf(command.user() == null ? 0 : command.user()),
            String.join(" ", FROM_PASSWD.stream().filter(command.env()::containsKey).toList())));
        argv.addAll(command.words());
        String what = "the command lane of '" + handle + "'";
        // As root: the wrapper switches to the command's user itself, with that user's groups (see the class note).
        Map<String, Object> started = GuestUnreachable.asking(handle,
            () -> this.incus.startStreamedExec(handle, argv, command.env(), null, null));
        IncusConsoleOperation operation = IncusConsoleOperation.link(this.incus, started, what);
        Call call = new Call(handle, token);
        try {
            call.link(operation, started, what);
            this.contain(handle, token, command.processes(), command.user() == null ? 0 : command.user());
            call.stdin.send(GO);
            call.stdin.close();
            FramedExec ran = this.pump(call, operation.data().operationPath(), command.deadlineMs(), frames);
            if (!call.end()) {
                throw new IOException("The command in '" + handle + "' ended, but processes it started could not"
                    + " be ended");
            }
            return ran;
        } finally {
            call.closeStreams();
            if (!call.end()) {
                Blast.log("INCUS COMMAND: the processes of a command in", handle, "could not be ended");
            }
            operation.close();
            call.awaitHelpers();
        }
    }

    /**
     * Runs a command that ends itself ({@link IncusFollowedCommands}), its output handed to {@code frames} until it
     * ended, the deadline passed or the closer handed to {@code started} ran: the last two let go of the read and end
     * nothing.
     *
     * AIDEV-NOTE: a stream the daemon lost after the start is no failure of the command, which runs on: it reads as
     * ended here, and the caller asks the command's record how it stands.
     */
    @NonNull FramedExec follow(@NonNull String handle, @NonNull List<String> argv,
                               ExecSupport.@NonNull ExecOptions options, @Nullable Integer user, long deadlineMs,
                               @NonNull ExecFrames frames, @NonNull Consumer<Runnable> started) throws IOException {
        String what = "the followed command of '" + handle + "'";
        Map<String, Object> asked = GuestUnreachable.asking(handle, () -> this.incus.startStreamedExec(handle, argv,
            options.env(), user, options.workdir()));
        IncusConsoleOperation operation = IncusConsoleOperation.link(this.incus, asked, what);
        Call call = new Call(handle, null);
        try {
            call.link(operation, asked, what);
            call.stdin.close();
            started.accept(call::letGo);
            String path = operation.data().operationPath();
            try {
                FramedExec read = this.pump(call, path, deadlineMs, frames);
                return read.timedOut() ? read : new FramedExec(this.incus.execReturn(path, HOUSEKEEPING_MS), false);
            } catch (IOException lost) {
                Blast.log("INCUS COMMAND: the stream of", what, "was lost:", lost.getMessage());
                return new FramedExec(-1, false);
            }
        } finally {
            call.closeStreams();
            operation.close();
            call.awaitHelpers();
        }
    }

    /**
     * Moves the waiting wrapper into its own capped group; one not running yet is looked for again.
     *
     * @throws GuestCannotHold when the guest cannot give it such a group: it is never told to go
     * @throws IOException     when the wrapper never appeared, or the daemon failed
     */
    private void contain(@NonNull String handle, @NonNull String token, int processes, int uid) throws IOException {
        int code = Retry.of(FIND_AGAIN, FIND_TRIES)
            .judgedBy(failed -> failed instanceof TryAgain || failed instanceof IncusClient.ApiException
                ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
            .<Integer, IOException>run(() -> {
                int ran = this.housekeeping(handle, CONTAIN, "hohenheim-contain", token, String.valueOf(processes),
                    String.valueOf(uid));
                if (ran == NOT_FOUND_YET) {
                    throw new TryAgain(ran);
                }
                return ran;
            });
        if (code == CANNOT_SWITCH_USER) {
            throw GuestCannotHold.cannotSwitchUser("'" + handle + "' has no setpriv or getent to run a command as its"
                + " user with that user's groups (exit " + code + "); the command was not run");
        }
        if (code == CANNOT_HOLD || NO_SHELL.contains(code)) {
            throw new GuestCannotHold("'" + handle + "' cannot hold a command's limits (no writable cgroup v2 with"
                + " the pids controller below its root at " + GROUPS + ", or no /bin/sh; exit " + code + "); the"
                + " command was not run");
        }
        if (code != 0) {
            throw new IOException("The command in '" + handle + "' could not be put in its own control group (exit "
                + code + "); it was not run");
        }
    }

    /**
     * Kills every process of the command's group and removes it, tried as the Docker lane tries its kill
     * ({@link KillTries}): a guest at its process limit may refuse the exec a moment.
     *
     * @return whether the group and every process in it are gone
     */
    private boolean release(@NonNull String handle, @NonNull String token) {
        try {
            return KillTries.retry(failed -> failed instanceof TryAgain || failed instanceof IncusClient.ApiException
                    ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
                .<Boolean, IOException>run(() -> {
                    int code = this.housekeeping(handle, RELEASE, "hohenheim-release", token);
                    if (code == STILL_HELD) {
                        throw new TryAgain(code);
                    }
                    return code == 0;
                });
        } catch (IOException failed) {
            Blast.log("INCUS COMMAND: ending the processes of a command in", handle, "failed:", failed.getMessage());
            return false;
        }
    }

    /** Runs one root script with its arguments; {@code name} is its {@code $0}. */
    private int housekeeping(@NonNull String handle, @NonNull String script, @NonNull String name,
                             @NonNull String... arguments) throws IOException {
        List<String> words = new ArrayList<>(List.of("/bin/sh", "-c", script, name));
        words.addAll(List.of(arguments));
        return this.incus.exec(handle, words, Map.of(), HOUSEKEEPING_MS).exitCode();
    }

    /** A housekeeping answer worth asking again. */
    private static final class TryAgain extends IOException {

        TryAgain(int code) {
            super("exit " + code);
        }
    }

    /**
     * Hands the command's output to {@code frames} until its process exited and both streams ended, or the deadline
     * closed them; for a followed command until its streams ended or were let go of, its exit code left unread (-1).
     *
     * AIDEV-NOTE: the command's group is released the moment its own process exited, before its streams ended: a
     * child it left in the background holds the same pipes open, so the streams would end only at the deadline.
     * Output already written stays in the pipes and is read to its end after the kill.
     *
     * @throws IOException when the sink failed or did not return within the write bound, or the daemon failed; a
     *                     sink's unchecked failure is thrown as it is
     */
    private @NonNull FramedExec pump(@NonNull Call call, @NonNull String operationPath, long deadlineMs,
                                     @NonNull ExecFrames frames) throws IOException {
        call.start(() -> read(call, call.stdout, Source.STDOUT));
        call.start(() -> read(call, call.stderr, Source.STDERR));
        if (!call.followed()) {
            call.start(() -> this.awaitExit(call, operationPath, deadlineMs));
        }
        // The deadline ends the command's processes from the watchdog's side: a sink that does not return cannot
        // hold them alive.
        Watchdog.Deadline deadline = Watchdog.schedule(() -> {
            call.endSoon();
            call.closeStreams();
        }, deadlineMs);
        Thread caller = Thread.currentThread();
        long writeBoundMs = ExecWriteBound.get().toMillis();
        int open = 2;
        Integer exit = null;
        Throwable failed = null;
        try {
            while (open > 0 || (exit == null && failed == null && !call.followed() && !deadline.expired())) {
                Piece piece = call.pieces.take();
                if (piece.source() == Source.EXIT) {
                    if (piece.failure() == null) {
                        exit = piece.exit();
                        call.end();
                    } else if (failed == null && !deadline.expired()) {
                        failed = piece.failure();
                        call.closeStreams();
                    }
                } else if (piece.data() == null) {
                    open--;
                    if (piece.failure() != null && failed == null && !call.isLetGo() && !deadline.expired()) {
                        failed = piece.failure();
                        call.closeStreams();
                    }
                } else if (failed == null) {
                    failed = handOver(call, frames, piece, caller, writeBoundMs);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while a command ran");
        } finally {
            deadline.cancel();
        }
        if (failed instanceof RuntimeException unchecked) {
            throw unchecked;
        }
        if (failed instanceof Error error) {
            throw error;
        }
        if (failed != null) {
            throw (IOException) failed;
        }
        if (call.followed()) {
            return new FramedExec(-1, call.isLetGo() || deadline.expired());
        }
        return exit == null ? new FramedExec(-1, true) : new FramedExec(exit, false);
    }

    /**
     * Gives one piece to the sink, bounded: a call that outlasts the write bound kills the command's group, closes its
     * streams and interrupts the caller.
     *
     * @return why the sink failed, null when it took the piece; the rest is then read and dropped, so no reader waits
     *         on a full queue
     */
    private static @Nullable Throwable handOver(@NonNull Call call, @NonNull ExecFrames frames, @NonNull Piece piece,
                                                @NonNull Thread caller, long writeBoundMs) {
        AtomicBoolean stuck = new AtomicBoolean();
        Watchdog.Deadline bound = Watchdog.schedule(() -> {
            stuck.set(true);
            call.endSoon();
            call.closeStreams();
            caller.interrupt();
        }, writeBoundMs);
        Throwable failed = null;
        try {
            frames.accept(piece.source() == Source.STDERR, piece.data());
        } catch (IOException | RuntimeException | Error sinkFailed) {
            failed = sinkFailed;
        } finally {
            bound.cancel();
        }
        if (stuck.get() || bound.expired()) {
            // The interrupt was this lane's own: cleared, so the end of the call can still ask the daemon.
            Thread.interrupted();
            return new IOException("The command's reader did not read within its write bound of " + writeBoundMs
                + " ms; its processes were ended", failed);
        }
        if (failed != null) {
            call.closeStreams();
        }
        return failed;
    }

    /** Waits for the command's own process to exit and queues its exit code, or why it has none. */
    private void awaitExit(@NonNull Call call, @NonNull String operationPath, long deadlineMs) {
        Piece ended;
        try {
            ended = new Piece(Source.EXIT, null, null,
                this.incus.execReturn(operationPath, deadlineMs + HOUSEKEEPING_MS));
        } catch (IOException failure) {
            ended = new Piece(Source.EXIT, null, failure, -1);
        }
        call.queue(ended);
    }

    /** Reads one output socket into the queue until it closes; its end (and failure) is one piece without data. */
    private static void read(@NonNull Call call, @NonNull IncusWebSocket socket, @NonNull Source source) {
        IOException failure = null;
        try {
            byte[] message;
            // A non-interactive exec's socket closes when its pipe ends; an empty message ends it too, as the
            // terminal of an interactive one does (IncusConsoleStream.ofProgram).
            while ((message = socket.receive()) != null && message.length > 0) {
                if (!call.queue(new Piece(source, message, null, 0))) {
                    return;
                }
            }
        } catch (IOException lost) {
            failure = lost;
        }
        call.queue(new Piece(source, null, failure, 0));
    }

    /** Where a piece comes from: one of the two output streams, or the end of the command's own process. */
    private enum Source { STDOUT, STDERR, EXIT }

    /** One piece of output; with no data the end of its stream, or for {@link Source#EXIT} the process's exit code. */
    private record Piece(@NonNull Source source, byte @Nullable [] data, @Nullable IOException failure, int exit) {}

    /**
     * One command's run: its sockets, its queue, the helper threads it started and the ending of its group, which
     * happens once whoever asks first (its end, its deadline, a stuck sink).
     */
    private final class Call {

        private final @NonNull String handle;
        private final @Nullable String token;
        private final BlockingQueue<Piece> pieces = new ArrayBlockingQueue<>(READ_AHEAD);
        private final List<Thread> helpers = new ArrayList<>();
        private final AtomicBoolean givenUp = new AtomicBoolean();
        private volatile @Nullable IncusWebSocket stdin;
        private volatile @Nullable IncusWebSocket stdout;
        private volatile @Nullable IncusWebSocket stderr;
        private volatile boolean letGo;
        private boolean ended;

        /** @param token the command's group, null for a followed command: this call ends nothing of it */
        Call(@NonNull String handle, @Nullable String token) {
            this.handle = handle;
            this.token = token;
        }

        /** Links the command's three streams, which the daemon awaits before it starts the program. */
        void link(@NonNull IncusConsoleOperation operation, @NonNull Map<String, Object> started,
                  @NonNull String what) throws IOException {
            IncusClient incus = IncusCommandLane.this.incus;
            this.stdin = incus.operationWebSocket(operation.data());
            this.stdout = incus.operationWebSocket(
                IncusClient.OperationSocket.of(started, IncusClient.OperationSocket.STDOUT, what));
            this.stderr = incus.operationWebSocket(
                IncusClient.OperationSocket.of(started, IncusClient.OperationSocket.STDERR, what));
        }

        boolean followed() {
            return this.token == null;
        }

        /** Lets go of a followed command's output at once, from any thread. */
        void letGo() {
            this.letGo = true;
            this.closeStreams();
        }

        boolean isLetGo() {
            return this.letGo;
        }

        /** Starts one helper thread, which the end of the call waits for. */
        void start(@NonNull Runnable helper) {
            synchronized (this.helpers) {
                this.helpers.add(READERS.startBlockingThread(helper));
            }
        }

        /**
         * Queues a piece, waiting while the queue is full until the call gives up.
         *
         * @return false when the call gave up and the piece was dropped
         */
        boolean queue(@NonNull Piece piece) {
            try {
                while (!this.pieces.offer(piece, OFFER_MS, TimeUnit.MILLISECONDS)) {
                    if (this.givenUp.get()) {
                        return false;
                    }
                }
                return true;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        /** @return whether every process of the command's group is gone; a failed ending is tried again next call */
        synchronized boolean end() {
            if (this.token == null) {
                return true;
            }
            if (!this.ended) {
                this.ended = IncusCommandLane.this.release(this.handle, this.token);
            }
            return this.ended;
        }

        /** Ends the group on a helper thread of its own, for a watchdog that must not block. */
        void endSoon() {
            this.start(this::end);
        }

        void closeStreams() {
            for (IncusWebSocket socket : new IncusWebSocket[] {this.stdin, this.stdout, this.stderr}) {
                if (socket != null) {
                    socket.close();
                }
            }
        }

        /**
         * Gives up the queue and waits for every helper thread: the readers end with their closed sockets, the exit
         * waiter with its cancelled operation, a kill with its tries.
         */
        void awaitHelpers() {
            this.givenUp.set(true);
            long until = Now.millis() + HELPERS_MS;
            boolean interrupted = false;
            int index = 0;
            while (true) {
                Thread helper;
                synchronized (this.helpers) {
                    if (index >= this.helpers.size()) {
                        break;
                    }
                    helper = this.helpers.get(index);
                }
                this.pieces.clear();
                long left = until - Now.millis();
                if (left <= 0) {
                    Blast.log("INCUS COMMAND: a helper of a command in", this.handle, "did not end:", helper.getName());
                    break;
                }
                try {
                    helper.join(Math.min(left, OFFER_MS));
                } catch (InterruptedException interrupt) {
                    interrupted = true;
                }
                if (!helper.isAlive()) {
                    index++;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
