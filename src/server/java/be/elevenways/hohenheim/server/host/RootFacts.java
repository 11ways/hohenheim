package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What a machine shows at the root of a storage area now: the file system there, where that is mounted, and which of
 * the folders asked for are in it.
 *
 * @param type   the file system's type
 * @param source the file system's own name: its UUID, or for one without (ZFS) its dataset; empty where it was not read
 * @param mount  the mount point the root lies on, the root itself for one mounted there
 * @param seen   the folders asked for that are there
 * @param gone   those established not there; one in neither set could not be looked at
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record RootFacts(@NonNull String type, @NonNull String source, @NonNull String mount,
                        @NonNull Set<String> seen, @NonNull Set<String> gone) {

    private static final String TYPE = "type=";
    private static final String SOURCE = "source=";
    private static final String MOUNT = "mount=";
    private static final String SEEN = "seen=";
    private static final String GONE = "gone=";

    /**
     * Reads a root over a shell, as root where the machine's helper does it (PrivilegedHelper.AREA_LOOK_LINES).
     *
     * AIDEV-NOTE: found 2026-12-29 on Robbedoes: five app folders there are root's own, closed to the service, so as
     * itself it saw their volumes neither there nor gone and the area was never known by its data. An older helper
     * leaves it so: such a volume is in neither set.
     *
     * @return the facts, null when the machine did not answer or did not say what is mounted there
     */
    public static @Nullable RootFacts read(@NonNull HostShell shell, @NonNull String root,
                                           @NonNull Collection<String> folders) {
        List<String> asked = new ArrayList<>(List.of(root));
        asked.addAll(folders);
        HostShell.Result result = shell.run(PrivilegedHelper.readAsRoot(shell, PrivilegedHelper.Verb.AREA_LOOK,
            PrivilegedHelper.AREA_LOOK_LINES, asked));
        return result.ok() ? parse(result.text()) : null;
    }

    /** @return the facts those lines printed, null when they do not say what is mounted there */
    public static @Nullable RootFacts parse(@NonNull String output) {
        String type = "";
        String source = "";
        String mount = "";
        Set<String> seen = new LinkedHashSet<>();
        Set<String> gone = new LinkedHashSet<>();
        for (String line : output.split("\n")) {
            if (line.startsWith(TYPE)) {
                type = line.substring(TYPE.length()).trim();
            } else if (line.startsWith(SOURCE)) {
                source = line.substring(SOURCE.length()).trim();
            } else if (line.startsWith(MOUNT)) {
                mount = line.substring(MOUNT.length()).trim();
            } else if (line.startsWith(SEEN)) {
                seen.add(line.substring(SEEN.length()));
            } else if (line.startsWith(GONE)) {
                gone.add(line.substring(GONE.length()));
            }
        }
        return type.isEmpty() || mount.isEmpty() ? null : new RootFacts(type, source, mount, seen, gone);
    }

    /**
     * The file system and its place, as an area keeps it to know its data by.
     *
     * @return the identity, null where the file system's own name was not read
     */
    public @Nullable String identity() {
        return this.source.isEmpty() ? null : this.type + " " + this.source + " " + this.mount;
    }
}
