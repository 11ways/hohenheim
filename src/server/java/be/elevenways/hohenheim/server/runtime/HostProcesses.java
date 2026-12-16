package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.host.HostShell;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The processes of a command a container engine started, read from its host's {@code /proc}: each one's number on
 * the host, its number inside the workload's own process namespace and when it started.
 *
 * AIDEV-NOTE: the engine names only the command's own process, by its host number (Docker's exec Pid), while a
 * signal is sent inside the workload, where only its namespace number means anything; {@code NSpid} carries both.
 * The tree is the command's descendants by {@code /proc/<pid>/task/<tid>/children}, so a shell's child (the sleep of
 * {@code sh -c 'echo; sleep 600'}) ends with it. A process counts as gone once its number is free, names another
 * process (its start time differs) or is a zombie, which has ended and only waits for its parent.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HostProcesses {

    /** How long one read of the host's processes may take. */
    private static final long READ_SECONDS = 30;

    private HostProcesses() {
    }

    /**
     * One process of the tree.
     *
     * @param hostPid      its number in the host's process namespace
     * @param workloadPid  its number in the workload's process namespace (the level of the command's own process)
     * @param startTime    when it started, in clock ticks since the host booted, which tells it from a later process
     *                     given the same number
     */
    public record Process(long hostPid, long workloadPid, @NonNull String startTime) {
    }

    /**
     * @return the command's process and its descendants, empty when it is gone or the host could not be read
     */
    public static @NonNull List<Process> treeOf(@NonNull HostShell shell, long hostPid) {
        String script = "top=" + hostPid + "; level=$(awk '/^NSpid:/ { print NF - 1 }' /proc/$top/status"
            + " 2>/dev/null); [ -n \"$level\" ] || exit 0; all=$top; next=$top;"
            + " while [ -n \"$next\" ]; do kids=; for p in $next; do for c in /proc/$p/task/*/children; do"
            + " [ -r \"$c\" ] && kids=\"$kids $(cat \"$c\" 2>/dev/null)\"; done; done; next=$(echo $kids);"
            + " [ -z \"$next\" ] || all=\"$all $next\"; done;"
            + " for p in $all; do ns=$(awk -v l=\"$level\" '/^NSpid:/ { print $(l + 1) }' /proc/$p/status 2>/dev/null);"
            + " st=$(sed 's/.*) //' /proc/$p/stat 2>/dev/null | awk '{ print $20 }');"
            + " [ -n \"$ns\" ] && [ -n \"$st\" ] && echo \"$p $ns $st\"; done; true";
        HostShell.Result result = shell.run(script, READ_SECONDS);
        List<Process> tree = new ArrayList<>();
        if (!result.ok()) {
            return tree;
        }
        for (String line : result.text().split("\n")) {
            Process process = parse(line.trim());
            if (process != null) {
                tree.add(process);
            }
        }
        return tree;
    }

    /**
     * @return the host numbers of those of {@code tree} that still run; null when the host could not be read, which
     *         establishes nothing
     */
    public static @Nullable Set<Long> running(@NonNull HostShell shell, @NonNull List<Process> tree) {
        if (tree.isEmpty()) {
            return Set.of();
        }
        StringBuilder script = new StringBuilder();
        for (Process process : tree) {
            script.append("set -- $(sed 's/.*) //' /proc/").append(process.hostPid())
                .append("/stat 2>/dev/null); [ \"${1:-Z}\" != Z ] && [ \"${20:-}\" = '").append(process.startTime())
                .append("' ] && echo ").append(process.hostPid()).append("; ");
        }
        script.append("true");
        HostShell.Result result = shell.run(script.toString(), READ_SECONDS);
        if (!result.ok()) {
            return null;
        }
        Set<Long> running = new HashSet<>();
        for (String line : result.text().split("\n")) {
            if (line.trim().matches("\\d+")) {
                running.add(Long.parseLong(line.trim()));
            }
        }
        return running;
    }

    /** @return one line of {@link #treeOf}'s script, null for anything else */
    private static @Nullable Process parse(@NonNull String line) {
        String[] fields = line.split(" ");
        if (fields.length != 3 || !fields[0].matches("\\d+") || !fields[1].matches("\\d+")
                || !fields[2].matches("\\d+")) {
            return null;
        }
        return new Process(Long.parseLong(fields[0]), Long.parseLong(fields[1]), fields[2]);
    }
}
