package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.test.live.LiveLane;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.UUID;

/**
 * A live test's own volume root on the live host's btrfs filesystem, every subvolume made under it deleted and the
 * folder removed when it closes.
 *
 * AIDEV-NOTE: on Daystrom (read 2026-12-07) the root is ext4 and one separate btrfs device holds the Incus storage
 * pool, mounted here, and the deployed Hohenheim's volume root (its subvolume hohenheim-volumes); nightstrom not
 * re-read. The
 * root is a uuid-named sibling of the pool's own subvolumes ({@code images/}, {@code containers/}, ...), and nothing
 * here ever descends into those: the subvolume sweep is scoped to this root's own folder name.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LiveBtrfsRoot implements AutoCloseable {

    /** The btrfs filesystem to carve the root out of; override with {@code -Dhohenheim.live.btrfs.path}. */
    public static final String FILESYSTEM = System.getProperty(
        "hohenheim.live.btrfs.path", "/var/lib/incus/storage-pools/default");

    private final HostShell shell;
    private final String base;

    private LiveBtrfsRoot(@NonNull HostShell shell, @NonNull String base) {
        this.shell = shell;
        this.base = base;
    }

    /**
     * Make a fresh root on the host the shell reaches.
     *
     * @param host the host as the skip names it
     */
    public static @NonNull LiveBtrfsRoot carve(@NonNull HostShell shell, @NonNull String host) {
        HostShell.Result reachable = shell.run("echo ok");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no ssh to " + host + ": " + reachable.text());
        HostShell.Result probe = shell.run("stat -f -c %T " + HostShell.quote(FILESYSTEM)
            + "; command -v btrfs >/dev/null && echo has-btrfs");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, probe.ok() && probe.text().contains("btrfs")
            && probe.text().contains("has-btrfs"),
            FILESYSTEM + " on " + host + " is not a btrfs filesystem with btrfs-progs: " + probe.text());
        LiveBtrfsRoot root = new LiveBtrfsRoot(shell, FILESYSTEM + "/hohenheim-livetest-" + UUID.randomUUID());
        HostShell.Result made = shell.run("mkdir -p " + HostShell.quote(root.root()));
        LiveLane.require(LiveLane.Need.REMOTE_HOST, made.ok(), "could not create the test volume root: " + made.text());
        return root;
    }

    /** @return the volume root: an empty folder on btrfs */
    public @NonNull String root() {
        return this.base + "/volumes";
    }

    /** Removes exactly what was made under it: its subvolumes, deepest first, then its folder. */
    @Override
    public void close() {
        String name = this.base.substring(this.base.lastIndexOf('/') + 1);
        // Subvolumes cannot be rmdir'd, so they go by name first; the listing is scoped to this root's own folder.
        this.shell.run("btrfs subvolume list -o " + HostShell.quote(FILESYSTEM)
            + " 2>/dev/null | awk '{print $NF}' | grep -F " + HostShell.quote(name)
            + " | sort -r | while read -r p; do"
            + " btrfs subvolume delete " + HostShell.quote(FILESYSTEM) + "/\"$p\" >/dev/null;"
            + " done");
        this.shell.run("rm -rf " + HostShell.quote(this.base));
    }
}
