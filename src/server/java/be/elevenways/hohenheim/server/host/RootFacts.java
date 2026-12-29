package be.elevenways.hohenheim.server.host;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.LinkedHashSet;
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
     * Reads a root over a shell, as this controller (no helper).
     *
     * AIDEV-NOTE: a device's name (/dev/loop0, /dev/sdb1) is no identity: it changes between two starts of a machine.
     * A file system on a device whose UUID is not read (udev has not seen it yet, an unprivileged container) therefore
     * has no name here, which its reader takes as not known and never as another file system. A type that lies on no
     * device and has no UUID (a joined pool's mergerfs) is named by its type alone, as its source lists its drives.
     *
     * AIDEV-NOTE: the root is looked into first, so a mount made on first use (an automount) is there when it is read.
     *
     * @return the facts, null when the machine did not answer or did not say what is mounted there
     */
    public static @Nullable RootFacts read(@NonNull HostShell shell, @NonNull String root,
                                           @NonNull Collection<String> folders) {
        StringBuilder script = new StringBuilder("p=" + HostShell.quote(root) + "; ls -d \"$p/.\" >/dev/null 2>&1;"
            + " while [ ! -e \"$p\" ] && [ \"$p\" != / ]; do p=$(dirname \"$p\"); done;"
            + " t=$(findmnt -no FSTYPE --target \"$p\"); u=$(findmnt -no UUID --target \"$p\");"
            + " s=$(findmnt -no SOURCE --target \"$p\");"
            + " if [ -z \"$u\" ]; then case \"$t:$s\" in *:/dev/*) ;; zfs:*) u=\"$s\" ;; *) u=\"$t\" ;; esac; fi;"
            + " echo \"" + TYPE + "$t\"; echo \"" + SOURCE + "$u\";"
            + " echo \"" + MOUNT + "$(findmnt -no TARGET --target \"$p\")\";");
        if (!folders.isEmpty()) {
            script.append(" for f in");
            folders.forEach(folder -> script.append(' ').append(HostShell.quote(folder)));
            script.append("; do if [ -e \"$f\" ]; then echo \"" + SEEN + "$f\"; else d=\"${f%/*}\";"
                + " while [ -n \"$d\" ] && [ ! -e \"$d\" ]; do d=\"${d%/*}\"; done; [ -n \"$d\" ] || d=/;"
                + " if [ -d \"$d\" ] && [ -x \"$d\" ]; then echo \"" + GONE + "$f\"; fi; fi; done;");
        }
        script.append(" true");
        HostShell.Result result = shell.run(script.toString());
        if (!result.ok()) {
            return null;
        }
        String type = "";
        String source = "";
        String mount = "";
        Set<String> seen = new LinkedHashSet<>();
        Set<String> gone = new LinkedHashSet<>();
        for (String line : result.text().split("\n")) {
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
