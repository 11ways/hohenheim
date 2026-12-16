package be.elevenways.hohenheim.server.runtime;

import be.elevenways.hohenheim.server.host.HostShell;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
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
     * Who one process of a workload runs as, as the kernel checks its file access: its filesystem user and group and
     * its supplementary groups, numbers of the host.
     *
     * @param hostPid its number in the host's process namespace
     * @param name    its command's name, as the kernel keeps it
     * @param uid     its filesystem user
     * @param gid     its filesystem group
     * @param groups  its supplementary groups
     */
    public record Program(long hostPid, @NonNull String name, long uid, long gid, @NonNull Set<Long> groups) {

        /** @return its group and supplementary groups together */
        public @NonNull Set<Long> allGroups() {
            Set<Long> all = new LinkedHashSet<>();
            all.add(this.gid);
            all.addAll(this.groups);
            return all;
        }
    }

    /**
     * @return the command's process and its descendants, empty when it is gone or the host could not be read
     */
    public static @NonNull List<Process> treeOf(@NonNull HostShell shell, long hostPid) {
        List<Process> tree = treeRead(shell, hostPid);
        return tree == null ? new ArrayList<>() : tree;
    }

    /** @return {@link #treeOf}, null when the host could not be read, which establishes nothing */
    private static @Nullable List<Process> treeRead(@NonNull HostShell shell, long hostPid) {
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
            return null;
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

    /**
     * Reads who every process of the tree under {@code hostPid} runs as, from the host's {@code /proc}, which anyone
     * may read; a zombie, which has ended, is left out.
     *
     * AIDEV-NOTE: the filesystem ids (the fourth number of {@code Uid:} and {@code Gid:}) and {@code Groups:} are what
     * the kernel checks a file access against; an image that starts as root and switches to its own user (s6's
     * setuidgid, gosu, su-exec) sets that user's groups from its own group database, dropping the extra groups the
     * engine gave the first process, which is why this is read from the program and never from the workload's config.
     *
     * @return its processes, empty when it is gone; null when the host could not be read, which establishes nothing
     */
    public static @Nullable List<Program> programsOf(@NonNull HostShell shell, long hostPid) {
        List<Process> tree = treeRead(shell, hostPid);
        if (tree == null) {
            return null;
        }
        if (tree.isEmpty()) {
            return List.of();
        }
        StringBuilder script = new StringBuilder();
        for (Process process : tree) {
            script.append("awk -v p=").append(process.hostPid()).append(" '/^(Name|State|Uid|Gid|Groups):/ {"
                + " sub(/^[A-Za-z]+:[ \\t]*/, \"\"); gsub(/[ \\t]+/, \" \"); line = line \"|\" $0 }"
                + " END { if (line != \"\") print p line }' /proc/").append(process.hostPid())
                .append("/status 2>/dev/null; ");
        }
        script.append("true");
        HostShell.Result result = shell.run(script.toString(), READ_SECONDS);
        if (!result.ok()) {
            return null;
        }
        List<Program> programs = new ArrayList<>();
        for (String line : result.text().split("\n")) {
            Program program = program(line.trim());
            if (program != null) {
                programs.add(program);
            }
        }
        return programs;
    }

    /** @return one line of {@link #programsOf}'s script ({@code pid|name|state|uids|gids|groups}), null for a zombie */
    static @Nullable Program program(@NonNull String line) {
        String[] fields = line.split("\\|", -1);
        if (fields.length < 5 || !fields[0].matches("\\d+") || fields[2].startsWith("Z")) {
            return null;
        }
        String[] uids = fields[3].trim().split(" ");
        String[] gids = fields[4].trim().split(" ");
        if (uids.length != 4 || gids.length != 4 || !uids[3].matches("\\d+") || !gids[3].matches("\\d+")) {
            return null;
        }
        Set<Long> groups = new LinkedHashSet<>();
        if (fields.length > 5) {
            for (String group : fields[5].trim().split(" ")) {
                if (group.matches("\\d+")) {
                    groups.add(Long.parseLong(group));
                }
            }
        }
        return new Program(Long.parseLong(fields[0]), fields[1].trim(), Long.parseLong(uids[3]),
            Long.parseLong(gids[3]), groups);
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
