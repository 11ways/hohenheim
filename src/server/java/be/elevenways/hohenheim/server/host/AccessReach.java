package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Whether running programs may write in a shared folder, as the kernel answered the helper's {@code volume-reach} arm:
 * asked as each program's own user, group and groups, of the folder, its top folders and the folders directly in them,
 * on every drive of a pool and through its join.
 *
 * @param refused where a program is refused, one per top folder and place; empty when it may write everywhere asked
 * @param unread  why the kernel could not be asked (a drive away, an older helper), null when it answered: then
 *                {@link #refused} says nothing
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record AccessReach(@NonNull List<Refused> refused, @Nullable String unread) {

    /** The place a refusal through a pool's join carries, never a drive's UUID. */
    public static final String JOIN = "join";

    /**
     * One program, as the kernel checks its file access.
     *
     * @param uid    its user, never root's
     * @param gid    its group
     * @param groups its supplementary groups
     */
    public record Who(long uid, long gid, @NonNull List<Long> groups) {

        /** @return it as the helper takes it */
        @NonNull String argument() {
            return this.uid + ":" + this.gid + ":" + this.groups.stream().map(String::valueOf)
                .collect(Collectors.joining(","));
        }
    }

    /**
     * One refusal.
     *
     * @param who      the program's place in the list asked
     * @param place    the drive's UUID, {@link #JOIN}, or "-" for a folder of one filesystem
     * @param readOnly whether the place takes no write from anyone
     * @param top      the top folder, empty for the folder itself
     */
    public record Refused(int who, @NonNull String place, boolean readOnly, @NonNull String top) {
    }

    /** @return what the arm printed, read; an answer that is not whole is no answer */
    static @NonNull AccessReach parse(HostShell.@NonNull Result result) {
        List<Refused> refused = new ArrayList<>();
        boolean ended = false;
        for (String line : result.text().split("\n")) {
            String[] word = line.trim().split(" ");
            if ("@@done".equals(word[0])) {
                ended = true;
            } else if ("@@refused".equals(word[0]) && word.length == 6) {
                refused.add(new Refused(Integer.parseInt(word[1]), word[2], "readonly".equals(word[3]),
                    "-".equals(word[4]) ? "" : new String(HexFormat.of().parseHex(word[4]), StandardCharsets.UTF_8)));
            }
        }
        return result.ok() && ended ? new AccessReach(List.copyOf(refused), null)
            : new AccessReach(List.of(), result.text().isBlank() ? "the helper answered nothing" : result.text().trim());
    }
}
