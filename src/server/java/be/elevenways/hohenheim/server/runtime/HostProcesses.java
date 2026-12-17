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
     * its supplementary groups, numbers of the host; and where it stands in the tree.
     *
     * @param hostPid   its number in the host's process namespace
     * @param name      its command's name, as the kernel keeps it
     * @param uid       its filesystem user
     * @param gid       its filesystem group
     * @param groups    its supplementary groups
     * @param parentPid its parent's number in the host's process namespace, -1 where the read named none
     * @param arguments its command line, each argument as the kernel keeps it; empty where the read named none
     */
    public record Program(long hostPid, @NonNull String name, long uid, long gid, @NonNull Set<Long> groups,
                          long parentPid, @NonNull List<String> arguments) {

        public Program {
            arguments = List.copyOf(arguments);
        }

        /** @return its group and supplementary groups together */
        public @NonNull Set<Long> allGroups() {
            Set<Long> all = new LinkedHashSet<>();
            all.add(this.gid);
            all.addAll(this.groups);
            return all;
        }
    }

    /**
     * The programs of a tree read breadth first ({@link #programsOf}) less the starters at its top: a first process
     * whose one child runs exactly the command line its own ends with was started only to start that child (the
     * init Docker or an image puts first, tini, dumb-init, docker-init), so it is no program of the app.
     *
     * AIDEV-NOTE: decided from the tree, never from a list of init names (Ampcove's tini on Gobelijn, 2026-12-17, read
     * as its program): a process that starts a helper of its own (java and its ffmpeg) runs a command line of its own,
     * which the helper's is not the end of, so it stays the app's program. A process whose command line is not known
     * is never judged a starter.
     *
     * @return the programs from the first that is not a starter; the tree as it is when its top is none
     */
    public static @NonNull List<Program> beyondStarters(@NonNull List<Program> programs) {
        List<Program> rest = programs;
        while (rest.size() > 1) {
            Program first = rest.getFirst();
            List<Program> children = rest.stream().filter(program -> program.parentPid() == first.hostPid()).toList();
            if (children.size() != 1 || !startsOnly(first, children.getFirst()) || rest.get(1) != children.getFirst()) {
                break;
            }
            rest = rest.subList(1, rest.size());
        }
        return rest;
    }

    /** @return whether {@code parent}'s command line is longer than {@code child}'s and ends with all of it */
    private static boolean startsOnly(@NonNull Program parent, @NonNull Program child) {
        List<String> own = parent.arguments();
        List<String> started = child.arguments();
        return !started.isEmpty() && own.size() > started.size()
            && own.subList(own.size() - started.size(), own.size()).equals(started);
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
     * may read, with its parent and its command line; a zombie, which has ended, is left out.
     *
     * AIDEV-NOTE: the filesystem ids (the fourth number of {@code Uid:} and {@code Gid:}) and {@code Groups:} are what
     * the kernel checks a file access against; an image that starts as root and switches to its own user (s6's
     * setuidgid, gosu, su-exec) sets that user's groups from its own group database, dropping the extra groups the
     * engine gave the first process, which is why this is read from the program and never from the workload's config.
     * The command line's arguments are separated by NUL in {@code /proc/<pid>/cmdline}; they are read as spaces, so an
     * argument holding a space reads as two, the same for a parent and its child.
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
            script.append("awk -v p=").append(process.hostPid()).append(" '/^PPid:/ { pp = $2 }"
                + " /^(Name|State|Uid|Gid|Groups):/ {"
                + " sub(/^[A-Za-z]+:[ \\t]*/, \"\"); gsub(/[ \\t]+/, \" \"); line = line \"|\" $0 }"
                + " END { if (line != \"\") printf \"%s%s|%s|\", p, line, pp }' /proc/").append(process.hostPid())
                .append("/status 2>/dev/null && tr '\\000' ' ' < /proc/").append(process.hostPid())
                .append("/cmdline 2>/dev/null; echo; ");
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

    /**
     * @return one line of {@link #programsOf}'s script ({@code pid|name|state|uids|gids|groups|ppid|arguments}), null
     *         for a zombie; a line without its last two fields names no parent and no command line
     */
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
        long parent = fields.length > 6 && fields[6].trim().matches("\\d+") ? Long.parseLong(fields[6].trim()) : -1;
        List<String> arguments = new ArrayList<>();
        if (fields.length > 7) {
            // A command line holding a "|" of its own was split with it: joined again.
            for (String argument : String.join("|", List.of(fields).subList(7, fields.length)).trim().split(" ")) {
                if (!argument.isEmpty()) {
                    arguments.add(argument);
                }
            }
        }
        return new Program(Long.parseLong(fields[0]), fields[1].trim(), Long.parseLong(uids[3]),
            Long.parseLong(gids[3]), groups, parent, arguments);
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
