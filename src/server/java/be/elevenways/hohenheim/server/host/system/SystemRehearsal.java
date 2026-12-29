package be.elevenways.hohenheim.server.host.system;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What an install would do, as the server's own package manager rehearsed it.
 *
 * @param takes  every package it would install, the new ones it needs among them
 * @param left   the asked ones it would leave out, each with why
 * @param fetch  the bytes it would download, null when not said
 * @param again  the services it would start again
 * @param waits  the programs that go on with the old files until the machine restarts
 * @param rooms  the places too full for it, empty when all fits
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SystemRehearsal(@NonNull List<Taken> takes, @NonNull List<Left> left, @Nullable Long fetch,
                              @NonNull List<String> again, @NonNull List<SystemState.Stale> waits,
                              @NonNull List<Room> rooms) {

    /** A package it would install: its version now, null for a new one, and the one it brings. */
    public record Taken(@NonNull String name, @Nullable String now, @NonNull String next) {
    }

    /** A package left out: why, as {@link SystemWords#left} words it, and the detail the package manager gave. */
    public record Left(@NonNull String name, @NonNull String why, @NonNull String detail) {
    }

    /** A place too full: the folder, the bytes needed there and the bytes free. */
    public record Room(@NonNull String folder, long needed, long free) {
    }

    /** @return the packages among them that take the server's apps away for a moment */
    public @NonNull List<String> appsAway() {
        return this.takes.stream().map(Taken::name).filter(SystemKept::runsApps).toList();
    }

    /** @return whether a restart of the machine is needed after it: it brings a new kernel */
    public boolean restartAfter() {
        return this.kernel() != null;
    }

    /** @return the kernel it brings, as its package names it; null when it brings none */
    public @Nullable String kernel() {
        return this.takes.stream().map(Taken::name).filter(name -> name.matches("linux-image-[0-9].*"))
            .map(name -> name.substring("linux-image-".length())).findFirst().orElse(null);
    }
}
