package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.protoblast.common.util.Uuids;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The followed commands of {@link IncusInstanceRuntime} ({@link ExecFollowSupport}): a command runs detached inside the
 * guest under a recorder that keeps its exit code and the end of its output, so it outlives its follower, is read after
 * a restart of Hohenheim and is ended with every process it started.
 *
 * AIDEV-NOTE: measured on daystrom 2026-12-22 (Incus 7.3; debian/13 and alpine/3.22 containers, a debian/13 virtual
 * machine): a follower that dies takes the daemon's own process of the exec with it, never the recorder, which has a
 * session of its own (setsid). Its output's pipe then breaks, so tee alone ignores SIGPIPE and goes on filling the
 * record; the command itself keeps its default. It needs no control group, unlike {@link IncusCommandLane}'s bounded
 * commands, so an openrc guest and a virtual machine carry it too.
 *
 * AIDEV-NOTE: a process number alone names no process (a guest that restarted gives it out again), so the record keeps
 * the recorder's start time beside it and a number started at another time is not the command.
 *
 * AIDEV-NOTE: every script runs as the command's own user, never as the guest's root for a command that is not: that
 * user may write the record, and a stop that trusted it as root would kill whatever process it names. A process the
 * command started as another user is then one the stop cannot end, and the stop says so.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class IncusFollowedCommands {

    /** The start time of the process whose {@code /proc/<n>/stat} line was read into {@code l}. */
    private static final String BORN = "$(set -- ${l##*) }; echo \"${20}\")";

    /** $1 is the record's token, the rest the command's own words; the exit code is the command's. */
    private static final String RECORDER = "f=" + ExecFollowSupport.RECORD + "$1; shift\n"
        + "read -r l < \"/proc/$$/stat\"\n"
        + "echo \"$$ " + BORN + "\" > \"$f.pid\"\n"
        + "mkfifo \"$f.out\" || exit 125\n"
        + "tail -c " + ExecFollowSupport.RECORD_TAIL + " < \"$f.out\" > \"$f.end\" &\n"
        + "{ \"$@\" 2>&1 < /dev/null; echo $? > \"$f.rc\"; } | (trap \"\" PIPE; exec tee \"$f.out\")\n"
        + "wait\n"
        + "rm -f \"$f.out\"\n"
        + "c=$(cat \"$f.rc\" 2>/dev/null); [ -n \"$c\" ] && mv -f \"$f.rc\" \"$f.code\"\n"
        + "exit \"${c:-126}\"\n";

    /** Starts the recorder ($1) in a session of its own and waits for it: what the daemon runs and may kill. */
    private static final String LAUNCH = "r=$1; shift; setsid /bin/sh -c \"$r\" \"$0\" \"$@\" & wait $!";

    /** Whether the guest can carry a recorder as the command's user; takes records a week old away. */
    private static final String PROBE = "for t in setsid tee tail mkfifo; do command -v \"$t\" >/dev/null || exit 3; done\n"
        + ": > " + ExecFollowSupport.RECORD + "probe-$$ && rm -f " + ExecFollowSupport.RECORD + "probe-$$ || exit 3\n"
        + "find /tmp -maxdepth 1 -name '.hohenheim-exec-*' -mtime +7 -exec rm -f {} + 2>/dev/null\n"
        + "exit 0\n";

    /** Prints what {@link ExecFollowSupport.ExecReading#ofRecord} reads. */
    private static final String READ = "exec 2>/dev/null; f=" + ExecFollowSupport.RECORD + "$1\n"
        + "if [ -f \"$f.code\" ]; then echo \"code $(cat \"$f.code\")\"\n"
        + "elif read -r p b < \"$f.pid\" && read -r l < \"/proc/$p/stat\" && [ \"" + BORN + "\" = \"$b\" ]; then"
        + " echo running\n"
        + "else echo gone; fi\n"
        + "echo; cat \"$f.end\"; true\n";

    /**
     * Ends the recorder of the token $1, every process of its session and every one born of those: TERM, then KILL
     * after $2 seconds. Exit 0: all gone; 4: no such record; 5: one outlived the kill.
     */
    private static final String END = "exec 2>/dev/null; f=" + ExecFollowSupport.RECORD + "$1; g=$2\n"
        + "read -r s b < \"$f.pid\" || exit 4\n"
        + "if read -r l < \"/proc/$s/stat\" && [ \"" + BORN + "\" != \"$b\" ]; then exit 0; fi\n"
        + "tree() {\n"
        + "  n=\n"
        + "  while [ \"$k\" != \"$n\" ]; do n=$k\n"
        + "    for d in /proc/[0-9]*; do\n"
        + "      p=${d#/proc/}; case $k in *\" $p \"*) continue ;; esac\n"
        + "      read -r l < \"$d/stat\" || continue\n"
        + "      set -- ${l##*) }\n"
        + "      case $k in *\" $2 \"*|*\" $4 \"*) k=\"$k$p \" ;; esac\n"
        + "    done\n"
        + "  done\n"
        + "}\n"
        + "alive() {\n"
        + "  a=\n"
        + "  for p in $k; do\n"
        + "    read -r l < \"/proc/$p/stat\" || continue\n"
        + "    set -- ${l##*) }\n"
        + "    [ \"$1\" = Z ] || a=\"$a $p\"\n"
        + "  done\n"
        + "}\n"
        + "k=\" $s \"\n"
        + "for sig in TERM KILL; do\n"
        + "  tree; alive\n"
        + "  [ -n \"$a\" ] && kill -s \"$sig\" $a\n"
        + "  w=$g; [ \"$sig\" = KILL ] && w=5\n"
        + "  while alive; [ -n \"$a\" ] && [ \"$w\" -gt 0 ]; do sleep 1; w=$((w - 1)); done\n"
        + "  [ -n \"$a\" ] || { rm -f \"$f.out\"; exit 0; }\n"
        + "done\n"
        + "exit 5\n";

    /** The {@code $0} of every script here, which a guest's process list shows. */
    private static final String NAME = "hohenheim-exec";

    /** How long the probe and a read may take, and an ending past its grace. */
    private static final long ASK_MS = 30_000;

    private final @NonNull IncusClient incus;
    private final @NonNull IncusGuestLane guest;
    private final @NonNull IncusCommandLane commands;

    IncusFollowedCommands(@NonNull IncusClient incus, @NonNull IncusGuestLane guest,
                          @NonNull IncusCommandLane commands) {
        this.incus = incus;
        this.guest = guest;
        this.commands = commands;
    }

    /** {@link ExecFollowSupport#followExec}, as the user and in the directory a single-shot exec runs with. */
    @NonNull FramedExec follow(@NonNull InstanceSpec spec, @NonNull List<String> command,
                               ExecSupport.@NonNull ExecOptions options, long deadlineMs, @NonNull ExecFrames frames,
                               ExecFollowSupport.@NonNull Started started) throws IOException {
        this.guest.requireReachable(spec, "a command");
        String handle = spec.handle();
        int carries = GuestUnreachable.asking(handle, () -> this.incus.exec(handle,
            List.of("/bin/sh", "-c", PROBE, NAME), options.env(), spec.runUser(), null, ASK_MS)).exitCode();
        if (carries != 0) {
            throw GuestCannotHold.cannotFollow("'" + handle + "' has no /bin/sh, setsid, tee, tail or mkfifo, or no"
                + " /tmp to write in (exit " + carries + "); the command was not run");
        }
        String token = Uuids.v7().toString();
        List<String> argv = new ArrayList<>(List.of("/bin/sh", "-c", LAUNCH, NAME, RECORDER, token));
        argv.addAll(command);
        return this.commands.follow(handle, argv, options, spec.runUser(), deadlineMs, frames,
            letGo -> started.started(token, letGo));
    }

    /** {@link ExecFollowSupport#readExec}. */
    ExecFollowSupport.@NonNull ExecReading read(@NonNull InstanceSpec spec, @NonNull String token) throws IOException {
        IncusClient.ExecResult read = this.incus.exec(spec.handle(), List.of("/bin/sh", "-c", READ, NAME, token),
            Map.of(), spec.runUser(), null, ASK_MS);
        return read.exitCode() == 0 ? ExecFollowSupport.ExecReading.ofRecord(read.output())
            : ExecFollowSupport.ExecReading.UNKNOWN;
    }

    /** {@link ExecFollowSupport#endExec}. */
    boolean end(@NonNull InstanceSpec spec, @NonNull String token, @NonNull Duration grace) throws IOException {
        return this.incus.exec(spec.handle(), List.of("/bin/sh", "-c", END, NAME, token,
            String.valueOf(Math.max(1, grace.toSeconds()))), Map.of(), spec.runUser(), null,
            grace.toMillis() + ASK_MS).exitCode() == 0;
    }
}
