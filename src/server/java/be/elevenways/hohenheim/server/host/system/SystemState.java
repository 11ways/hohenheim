package be.elevenways.hohenheim.server.host.system;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What a server said of its operating system, taken apart.
 *
 * AIDEV-NOTE: "packages" null is a system whose packages this Hohenheim cannot read: never "up to date". An unread
 * thing stays null, never empty: a kernel that is not among the installed ones claims no restart.
 *
 * @param os       its name as it calls itself ("Debian GNU/Linux 13 (trixie)"), null when it said none
 * @param version  its version number ("13"), null when it has none
 * @param kernel   the kernel that runs, null when it said none
 * @param newest   the newest kernel installed, null when the running one is not among those it listed
 * @param packages what its package manager said, null where none is read
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SystemState(@Nullable String os, @Nullable String version, @Nullable String kernel,
                          @Nullable String newest, @Nullable Packages packages) {

    /**
     * One update that waits.
     *
     * @param name     the package, as an install names it
     * @param what     the package's own line about itself, null when it said none
     * @param now      the version installed
     * @param next     the version an install brings
     * @param source   whose archive it comes from ("Debian-Security", "Docker CE"), null when not said
     * @param security whether any version newer than the installed one stands in a security archive
     * @param held     whether the machine was told to hold it back
     */
    public record Update(@NonNull String name, @Nullable String what, @NonNull String now, @NonNull String next,
                         @Nullable String source, boolean security, boolean held) {
    }

    /** One installed package. */
    public record Installed(@NonNull String name, @NonNull String architecture, @NonNull String version,
                            @NonNull String what) {
    }

    /** A running program that holds a replaced file: its service, or "session" or "system". */
    public record Stale(@NonNull String unit, @NonNull String program) {
    }

    /**
     * One change of the packages from the machine's own log, made by other hands than this Hohenheim's installs.
     *
     * @param by      who asked, as the machine names them, null when it does not say
     * @param itself  whether the machine's own nightly updates did it
     * @param updated the packages updated
     * @param added   the packages installed
     * @param removed the packages removed
     * @param older   the packages put back to an older version
     * @param error   what went wrong, null when nothing
     */
    public record Change(@Nullable Instant at, @Nullable String by, boolean itself, @NonNull List<String> updated,
                         @NonNull List<String> added, @NonNull List<String> removed, @NonNull List<String> older,
                         @Nullable String error) {

        /** @return how many packages it changed */
        public int count() {
            return this.updated.size() + this.added.size() + this.removed.size() + this.older.size();
        }
    }

    /**
     * The daily copy of the package database.
     *
     * @param changed the packages changed since it was made, which putting it back forgets
     */
    public record Copy(@NonNull Instant at, int packages, @NonNull List<String> changed) {
    }

    /**
     * What the package manager said.
     *
     * @param listsAt   when its lists were last read for sure, null when not known
     * @param sources   each source that would not be read, in the package manager's words
     * @param broken    what it finds wrong with its own database, empty when it is whole
     * @param updates   every update that waits, by name
     * @param installed how many packages are installed
     * @param stale     the running programs that hold replaced files
     * @param restart   the packages that asked for a restart of the machine
     * @param own       whether the machine installs updates by itself every night
     * @param taken     whether Hohenheim switched that off
     * @param kept      the configuration files with a newer version beside the changed one
     * @param copy      the daily copy of its database, null when there is none
     * @param holders   the programs changing packages when it was read
     * @param changes   what its log says of the last weeks, newest first
     */
    public record Packages(@Nullable Instant listsAt, @NonNull List<String> sources, @NonNull List<String> broken,
                           @NonNull List<Update> updates, int installed, @NonNull List<Stale> stale,
                           @NonNull List<String> restart, boolean own, boolean taken, @NonNull List<String> kept,
                           @Nullable Copy copy, @NonNull List<String> holders, @NonNull List<Change> changes) {

        /** @return the security updates that wait */
        public @NonNull List<Update> security() {
            return this.updates.stream().filter(Update::security).toList();
        }

        /** @return the updates that wait and are no security updates */
        public @NonNull List<Update> others() {
            return this.updates.stream().filter(update -> !update.security()).toList();
        }

        /** @return the same with none of these packages waiting: what went in after this was said */
        public @NonNull Packages without(@NonNull Collection<String> names) {
            return new Packages(this.listsAt, this.sources, this.broken,
                this.updates.stream().filter(update -> !names.contains(update.name())).toList(), this.installed,
                this.stale, this.restart, this.own, this.taken, this.kept, this.copy, this.holders, this.changes);
        }
    }

    /** @return whether the machine runs an older kernel than the newest installed; one not told claims nothing */
    public boolean kernelWaits() {
        return this.newest != null && this.kernel != null && !this.newest.equals(this.kernel);
    }

    /** @return whether the machine needs a restart, by its kernel or by a package that asked for one */
    public boolean restartNeeded() {
        return this.kernelWaits() || this.packages != null && !this.packages.restart().isEmpty();
    }

    /** @return the state with its system and kernel read, which every system says the same way */
    static @NonNull SystemState of(@NonNull Map<String, List<String>> sections, @Nullable Packages packages) {
        String pretty = null;
        String version = null;
        for (String line : sections.getOrDefault("os", List.of())) {
            int is = line.indexOf('=');
            String value = is < 0 ? "" : line.substring(is + 1).replace("\"", "").strip();
            if (line.startsWith("PRETTY_NAME=")) {
                pretty = value;
            } else if (line.startsWith("VERSION_ID=")) {
                version = value;
            }
        }
        List<String> kernels = sections.getOrDefault("kernel", List.of());
        String running = kernels.isEmpty() ? null : kernels.getFirst().strip();
        List<String> there = kernels.size() < 2 ? List.of() : kernels.subList(1, kernels.size());
        return new SystemState(pretty, version, running, there.contains(running) ? there.getLast() : null, packages);
    }
}
