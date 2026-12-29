package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A server's storage roots that lie in a loop file, kept on direct I/O: the minute reading finds one that goes through
 * the page cache ({@link #READ}, no root needed) and the privileged helper's loop-direct arm switches it.
 *
 * AIDEV-NOTE: through the page cache, the loop driver charges the file's cache to the memory of the app that writes and
 * the kernel kills in that app (the cause and its proof stand at the helper's arm). The kernel forgets the switch at
 * every unmount, so nothing here remembers a success: each minute's reading is what is true, and a restart of the
 * machine or a remount is found by the next one.
 *
 * AIDEV-NOTE: only a refusal is stored and said, root by root, and a root's stands until that root was answered or
 * read otherwise. A helper too old for the arm, a missing one and an ask that failed or left a root unanswered are kept
 * in memory alone ({@link #UNANSWERED}) and asked again after {@link #RETRY}, never each minute: an ask may hold the
 * minute reading for {@link #ASK_SECONDS}. A start of Hohenheim, which every deploy of a newer helper brings, asks at
 * once. Judged on every record with storage areas of its own, never only on the one its machine is driven through: the
 * areas are the record's.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LoopDirectIo {

    /** The capabilities key of a refusal, on the record whose areas lie there; empty once it is over. */
    static final String KEY = "loop_direct_io";

    /** The read line this says. */
    public static final String READ_LOOPS = "loop_direct_io";

    /** The minute script's part. */
    static final String PART = "loops";

    /** The kernel's mount table. */
    public static final String MOUNTS = "/proc/mounts";

    /** Where the kernel says how each loop device reads and writes its file (the helper's LOOP_BLOCKS). */
    public static final String BLOCKS = "/sys/block";

    /** The arm's word for a root with no loop device under it. */
    public static final String NONE = "none";

    /** The arm's word for a loop device that was on direct I/O already. */
    public static final String DIRECT = "direct";

    /** The arm's word for a loop device it put on direct I/O. */
    public static final String SWITCHED = "switched";

    /** The arm's word for a loop device that refused direct I/O and is as it was. */
    public static final String REFUSED = "refused";

    /** The arm's word where the machine did not say what a root lies on or how it is written. */
    public static final String UNKNOWN = "unknown";

    /** How the arm starts the line after a refusal, followed by what the machine said. */
    public static final String WHY = "why ";

    /** How long a refusal stands before the machine is asked again: its disk decides it, which rarely changes. */
    public static final Duration RETRY = Duration.ofHours(1);

    /** The part of the minute's script: one {@code <device> <1|0|-> <mount>} line per mount from a loop device. */
    public static final String READ = "echo '" + HostReadings.MARK + PART + "'; while read -r s m r; do case \"$s\" in "
        + "/dev/loop[0-9]*) echo \"$s $(cat \"" + BLOCKS + "/${s#/dev/}/loop/dio\" 2>/dev/null || echo -) $m\";; "
        + "esac; done < " + MOUNTS + "; ";

    /** How long the arm is waited for: the kernel writes the file's cache out before it switches. */
    private static final long ASK_SECONDS = 60;

    /**
     * One mount from a loop device.
     *
     * @param direct whether it is read and written directly, null where the kernel did not say
     */
    public record Mounted(@NonNull String device, @Nullable Boolean direct, @NonNull String mount) {

        /** @return whether the root lies on this mount */
        boolean holds(@NonNull String root) {
            return root.equals(this.mount) || root.startsWith(this.mount.endsWith("/") ? this.mount : this.mount + "/");
        }
    }

    /**
     * The storage roots a server refused to put on direct I/O.
     *
     * @param why what the machine said of each root, empty where it gave no reason
     * @param at  when one of them was last refused
     */
    record Refusal(@NonNull Map<String, String> why, @NonNull Instant at) {
    }

    /** The servers whose last ask left a cached root unanswered, by id, with when they were asked. */
    private static final Map<Integer, Instant> UNANSWERED = new ConcurrentHashMap<>();

    private LoopDirectIo() {
    }

    /** @return the mounts the lines of the minute's part name */
    static @NonNull List<Mounted> found(@NonNull List<String> lines) {
        List<Mounted> found = new ArrayList<>();
        for (String line : lines) {
            String[] fields = line.split(" ", 3);
            if (fields.length == 3) {
                found.add(new Mounted(fields[0], "1".equals(fields[1]) ? Boolean.TRUE
                    : "0".equals(fields[1]) ? Boolean.FALSE : null, HostReadings.unescaped(fields[2])));
            }
        }
        return found;
    }

    /**
     * Settles a server's minute: its helper asked where a storage root of it lies on a cached loop device, a refusal
     * recorded on the record given (not saved) for the roots that refused, each taken off once it is cached no more.
     */
    public static void settle(@NonNull Row server, HostReadings.@NonNull Reading reading, @NonNull Instant at) {
        List<Mounted> loops = reading.loops();
        if (loops == null || server.get(HostModel.QUARANTINED_AT) != null || !ServerMachines.reachesItself(server)) {
            return;
        }
        Refusal before = refusalOf(server);
        if (loops.isEmpty() && before == null) {
            return;
        }
        List<String> cached = new ArrayList<>();
        // What stood of a root the kernel does not speak of now, or that is cached still, stands until it is answered.
        Map<String, String> standing = new LinkedHashMap<>();
        for (StorageAreas.Area area : StorageAreas.of(server)) {
            Mounted under = under(area.root(), loops);
            if (under == null || Boolean.TRUE.equals(under.direct())) {
                continue;
            }
            if (under.direct() != null) {
                cached.add(area.root());
            }
            if (before != null && before.why().containsKey(area.root())) {
                standing.put(area.root(), before.why().get(area.root()));
            }
        }
        Refusal kept = before == null ? null : new Refusal(standing, before.at());
        keep(server, kept, at);
        if (!cached.isEmpty() && due(server, before, cached, at)) {
            ask(server, kept, cached, at);
        }
    }

    /** @return whether the server is asked now: a root cached that did not refuse, or the wait after its last answer */
    private static boolean due(@NonNull Row server, @Nullable Refusal before, @NonNull List<String> cached,
                               @NonNull Instant at) {
        Instant unanswered = UNANSWERED.get((Integer) server.get(HostModel.ID));
        if (unanswered != null && at.isBefore(unanswered.plus(RETRY))) {
            return HelperRefusals.outgrown(server, PrivilegedHelper.Verb.LOOP_DIRECT, null);
        }
        return before == null || !before.why().keySet().containsAll(cached) || !at.isBefore(before.at().plus(RETRY));
    }

    /** @return the loop mount the root lies on, the deepest where one lies in another; null for none */
    private static @Nullable Mounted under(@NonNull String root, @NonNull List<Mounted> loops) {
        Mounted under = null;
        for (Mounted loop : loops) {
            if (loop.holds(root) && (under == null || loop.mount().length() >= under.mount().length())) {
                under = loop;
            }
        }
        return under;
    }

    /**
     * Asks the helper to put the server's loop devices on direct I/O and records what each root of {@code cached} was
     * answered: refused, or over; a root it did not answer keeps what {@code before} says of it.
     */
    private static void ask(@NonNull Row server, @Nullable Refusal before, @NonNull List<String> cached,
                            @NonNull Instant at) {
        Integer id = server.get(HostModel.ID);
        // Unanswered until every cached root is: an ask that throws or fails waits as one that says nothing.
        UNANSWERED.put(id, at);
        HostShell shell = HostShell.forHost(server);
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.LOOP_DIRECT),
            ASK_SECONDS);
        String text = result.text();
        HelperRefusals.heard(server, PrivilegedHelper.Verb.LOOP_DIRECT, result.ok() ? null : text);
        if (!result.ok()) {
            if (!PrivilegedHelper.lacks(text)) {
                Blast.log("LOOP FILES:", server.get(HostModel.NAME), "gave no answer -", PrivilegedHelper.saidBy(text));
            }
            return;
        }
        Set<String> answered = new HashSet<>();
        Map<String, String> refused = new LinkedHashMap<>();
        String asked = null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith(WHY)) {
                // The reason of the root refused on the line before.
                if (asked != null) {
                    refused.put(asked, line.substring(WHY.length()).trim());
                }
                asked = null;
                continue;
            }
            asked = null;
            String[] said = line.split(" ", 3);
            if (said.length < 3 || !cached.contains(said[2])) {
                continue;
            }
            switch (said[0]) {
                case REFUSED -> {
                    asked = said[2];
                    refused.put(asked, "");
                    answered.add(asked);
                }
                case SWITCHED -> {
                    Blast.log("LOOP FILES:", server.get(HostModel.NAME), "writes", said[2], "directly now, through",
                        said[1]);
                    answered.add(said[2]);
                }
                case DIRECT, NONE -> answered.add(said[2]);
                default -> {
                    // Unknown, or a word this build does not know: no answer.
                }
            }
        }
        if (answered.containsAll(cached)) {
            UNANSWERED.remove(id);
        }
        Map<String, String> why = new LinkedHashMap<>();
        if (before != null) {
            why.putAll(before.why());
            why.keySet().removeAll(answered);
        }
        why.putAll(refused);
        keep(server, new Refusal(why, before != null && refused.isEmpty() ? before.at() : at), at);
    }

    /** Records what is refused now on the record given without saving it, only where that changed; none for no root. */
    private static void keep(@NonNull Row server, @Nullable Refusal now, @NonNull Instant at) {
        Refusal stored = refusalOf(server);
        if (now == null || now.why().isEmpty()) {
            if (stored != null) {
                HostPreflight.recordKeyed(server, Map.of(KEY, Map.of()), at);
            }
            return;
        }
        if (now.equals(stored)) {
            return;
        }
        List<Map<String, String>> roots = new ArrayList<>();
        now.why().forEach((root, words) -> roots.add(Map.of("root", root, "words", words)));
        HostPreflight.recordKeyed(server, Map.of(KEY, Map.of("roots", roots, "at", now.at().toString())), at);
    }

    /** @return the refusal kept on a record, null for none */
    static @Nullable Refusal refusalOf(@NonNull Row server) {
        if (!(server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> capabilities)
                || !(capabilities.get(KEY) instanceof Map<?, ?> stored)
                || !(stored.get("roots") instanceof List<?> roots) || !(stored.get("at") instanceof String at)) {
            return null;
        }
        Map<String, String> why = new LinkedHashMap<>();
        for (Object each : roots) {
            if (each instanceof Map<?, ?> one && one.get("root") instanceof String root) {
                why.put(root, one.get("words") instanceof String words ? words : "");
            }
        }
        return why.isEmpty() ? null : new Refusal(why, Instant.parse(at));
    }

    /**
     * @return what a server's refusal means for its apps, in words, with what the machine said where it gave a reason;
     *         null while there is nothing to act on, which says nothing of roots that are well
     */
    public static @Nullable Microcopy words(@NonNull Row server) {
        Refusal refusal = refusalOf(server);
        if (refusal == null) {
            return null;
        }
        Microcopy means = HohenheimMicrocopy.SERVER_OVERVIEW.of("loop_cached_words")
            .withArg("count", refusal.why().size()).withArg("roots", String.join(", ", refusal.why().keySet()));
        Set<String> said = new LinkedHashSet<>(refusal.why().values());
        said.remove("");
        return said.isEmpty() ? means : Microcopy.concat(List.of(means, Microcopy.literal(" "),
            HohenheimMicrocopy.SERVER_OVERVIEW.of("loop_cached_said").withArg("words", String.join("; ", said))));
    }

    /** The read lines of servers with such a refusal: one line each, none for every other server. */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access) {
        return ServerMachines.readLines(keys,
            (server, all, controllerId) -> ServerMachines.line(READ_LOOPS, access, words(server)));
    }
}
