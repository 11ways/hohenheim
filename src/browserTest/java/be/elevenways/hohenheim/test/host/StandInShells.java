package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostShell;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A class's stand-in for every server's shell, put back as it found it.
 *
 * AIDEV-NOTE: what was installed before is often nothing (null), which the put back restores too: a put back that
 * skipped a null kept the stand-in past its class, reading the controller's own machine through it for every later
 * class of the JVM (ExclusiveVolumeReleaseDrainTest until 7fff467e4; three live classes until LE9, 2026-12-17).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StandInShells {

    private final HostShell.@Nullable Shells before;
    private boolean restored;

    private StandInShells(HostShell.@Nullable Shells before) {
        this.before = before;
    }

    /** @return the install of {@code standIn} for every server, what was installed before captured first */
    public static @NonNull StandInShells install(HostShell.@NonNull Shells standIn) {
        StandInShells taken = new StandInShells(HostShell.SHELLS.installed());
        HostShell.SHELLS.install(standIn);
        return taken;
    }

    /** Puts back what was installed before, nothing included; a second call does nothing. */
    public void restore() {
        if (!this.restored) {
            this.restored = true;
            HostShell.SHELLS.restoreInstalled(this.before);
        }
    }
}
