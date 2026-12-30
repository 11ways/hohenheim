package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one call of the helper's volume-repair arm ({@link PrivilegedHelper.Verb#VOLUME_REPAIR}) walked of a shared
 * folder: its counts, the top folders it walked in their own group and those it left alone, a few examples, and where
 * the next call goes on, or the arm's refusal.
 *
 * AIDEV-NOTE: fail closed. An answer without its counts and without @@done or @@next (an older helper's usage, a
 * shell that never reached it) is no walk: {@link #refusal} carries the text, and nothing of it is counted.
 *
 * @param walked    the entries looked at
 * @param entries   the entries changed, or that a preview would change
 * @param groups    of those, the entries given their folder's group
 * @param modes     of those, the entries given the group's rights
 * @param acls      of those, the folders given the group's rights on what is made in them
 * @param named     of those, the entries of a folder of several groups given every group of the folder by name
 * @param world     the entries anyone may change, left so
 * @param closed    the entries anyone could change that the walk closed to others, or that a preview would
 * @param links     the links, never followed nor changed
 * @param other     the entries neither a plain file nor a folder, or carrying a set-id bit, left as they are
 * @param elsewhere the folders on another filesystem, not entered
 * @param drives    the places walked: a pool's drives, 1 for a plain folder
 * @param tops      a join's top folders walked, by name, with the group each keeps
 * @param foreign   a join's top folders left alone, by name, with the group that is none of the folder's
 * @param every     the groups the walk has every entry name (all the folder's), empty from a helper older than
 *                  {@link PrivilegedHelper#NAMES_EVERY_GROUP_SINCE}, which named none but each entry's own
 * @param absent    whether the top folder asked for is not there
 * @param next      where the next call goes on, as the arm printed it; null once the walk ended
 * @param refusal   the arm's words when it refused or stopped on a failure; null when it answered
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record AccessWalk(long walked, long entries, long groups, long modes, long acls, long named, long world,
                         long closed, long links, long other, long elsewhere, int drives,
                         @NonNull Map<String, Integer> tops, @NonNull Map<String, Integer> foreign,
                         @NonNull List<Integer> every, @NonNull List<Sample> samples, boolean absent,
                         @Nullable String next, @Nullable String refusal) {

    /** The most entries one call of a repair walks. */
    public static final int CALL_ENTRIES = 100_000;

    /** The most seconds one call of a repair walks. */
    public static final int CALL_SECONDS = 20;

    /**
     * The users a walk has every entry name beside the folder's groups.
     *
     * @param named   the users named, with the rights the folder's group has
     * @param leaving the users named once and no longer: their names are taken off
     */
    public record Users(@NonNull Set<Long> named, @NonNull Set<Long> leaving) {

        /** A walk that names no user and takes none off. */
        public static final Users NONE = new Users(Set.of(), Set.of());

        /** @return whether there is nobody to name nor to take off */
        public boolean isNone() {
            return this.named.isEmpty() && this.leaving.isEmpty();
        }
    }

    /**
     * One entry that changes, as the arm printed it.
     *
     * @param path     its path inside the folder, empty for the folder itself
     * @param from     its group before
     * @param to       its group after
     * @param fromMode its rights before, octal
     * @param toMode   its rights after, octal
     * @param acl      whether a folder is given the group's rights on what is made in it
     */
    public record Sample(@NonNull String path, int from, int to, @NonNull String fromMode, @NonNull String toMode,
                         boolean acl) {

        /** @return whether anyone could change the entry before and only its owner and group after */
        public boolean closed() {
            return (Integer.parseInt(this.fromMode, 8) & 2) != 0 && (Integer.parseInt(this.toMode, 8) & 2) == 0;
        }
    }

    /** @return whether the walk reached its end with no refusal */
    public boolean done() {
        return this.next == null && this.refusal == null;
    }

    /**
     * @return what the arm printed, read: its counts even when it refused after a part of the walk, which it changed
     *         all the same
     */
    public static @NonNull AccessWalk parse(HostShell.@NonNull Result result) {
        Map<String, Long> counts = new LinkedHashMap<>();
        Map<String, Integer> tops = new LinkedHashMap<>();
        Map<String, Integer> foreign = new LinkedHashMap<>();
        List<Sample> samples = new ArrayList<>();
        List<Integer> every = new ArrayList<>();
        List<String> said = new ArrayList<>();
        boolean absent = false;
        boolean ended = false;
        String next = null;
        for (String line : result.text().split("\n")) {
            String[] word = line.trim().split(" ", -1);
            if (!word[0].startsWith("@@")) {
                if (!line.isBlank()) said.add(line.trim());
                continue;
            }
            try {
                switch (word[0]) {
                    case "@@top" -> tops.put(text(word[1]), Integer.parseInt(word[2]));
                    case "@@foreign" -> foreign.put(text(word[1]), Integer.parseInt(word[2]));
                    case "@@sample" -> {
                        Sample sample = new Sample(word.length > 6 ? text(word[6]) : "", Integer.parseInt(word[1]),
                            Integer.parseInt(word[2]), word[3], word[4], "acl".equals(word[5]));
                        // Its rights are octal or the line is no sample: read as words, as any unread line is.
                        sample.closed();
                        samples.add(sample);
                    }
                    case "@@absent" -> absent = true;
                    case "@@every" -> {
                        for (String group : word[1].split(",")) {
                            every.add(Integer.parseInt(group));
                        }
                    }
                    case "@@done" -> ended = true;
                    case "@@next" -> {
                        if (word[1].matches("([0-9a-f]{2})+")) {
                            next = word[1];
                            ended = true;
                        }
                    }
                    default -> counts.put(word[0].substring(2), Long.parseLong(word[1]));
                }
            } catch (RuntimeException unread) {
                said.add(line.trim());
            }
        }
        String refusal = null;
        if (!result.ok() || !ended || !counts.containsKey("walked")) {
            refusal = said.isEmpty() ? "the helper answered nothing a repair reads" : String.join(" ", said);
            if (!counts.containsKey("walked")) {
                return new AccessWalk(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, Map.of(), Map.of(), List.of(), List.of(),
                    false, null, refusal);
            }
        }
        return new AccessWalk(counts.getOrDefault("walked", 0L), counts.getOrDefault("entries", 0L),
            counts.getOrDefault("groups", 0L), counts.getOrDefault("modes", 0L), counts.getOrDefault("acls", 0L),
            counts.getOrDefault("named", 0L), counts.getOrDefault("world", 0L), counts.getOrDefault("closed", 0L),
            counts.getOrDefault("links", 0L), counts.getOrDefault("other", 0L),
            counts.getOrDefault("elsewhere", 0L), counts.getOrDefault("drives", 0L).intValue(),
            Collections.unmodifiableMap(tops), Collections.unmodifiableMap(foreign), List.copyOf(every),
            List.copyOf(samples), absent, next, refusal);
    }

    /** @return a name the arm printed as hex, as text; a byte that is no UTF-8 reads as the replacement character */
    private static @NonNull String text(@NonNull String hex) {
        return new String(HexFormat.of().parseHex(hex), StandardCharsets.UTF_8);
    }
}
