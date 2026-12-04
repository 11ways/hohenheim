package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * The half of the driver seam a NEW app's landing (a copy, a restore to a new app) stands on: what it makes at the
 * daemon is noted as it makes it, and taken back by exactly those notes, never by the workload's name alone.
 *
 * AIDEV-NOTE: a landing makes things only under names nothing holds; each is noted once its name was found free and
 * BEFORE the request that makes it, so a landing cut off at any point has noted everything it may have made. A
 * request the daemon answers with "already exists" (another made the name between the look and the request) made
 * nothing, and its note is withdrawn, so the take-back never removes the other's. Measured on Incus 7.3 (Daystrom,
 * 2026-12-04): an instance create or copy onto a taken name answers at once, error_code 500, "Instance "X" already
 * exists"; a custom volume copy answers 409, "Volume by that name already exists"; neither starts an operation. A
 * daemon that silently reuses a name instead of refusing it (Docker's named volumes) leaves the window between the
 * look and the request open; its driver says so where it creates.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface LandingSupport {

    /**
     * Remove the workload and the volumes a landing noted it made, and nothing else; observed-absent is success.
     *
     * @param workload the workload's handle, null when the landing never asked for it
     */
    void takeBack(@Nullable String workload, @NonNull List<MadeVolume> volumes) throws IOException;

    /** Notes what a landing makes at the daemon, each before the request that makes it. */
    interface Made {

        /** The notes of a landing that keeps no journal (a migration's, an in-place restore's stand-in). */
        Made UNNOTED = new Made() {
            @Override
            public void workload(@NonNull String handle) {
            }

            @Override
            public void volume(@NonNull MadeVolume volume) {
            }

            @Override
            public void notWorkload(@NonNull String handle) {
            }

            @Override
            public void notVolume(@NonNull MadeVolume volume) {
            }
        };

        void workload(@NonNull String handle);

        void volume(@NonNull MadeVolume volume);

        /** Withdraws the note of a workload whose request the daemon refused as already existing. */
        void notWorkload(@NonNull String handle);

        /** Withdraws the note of a volume whose request the daemon refused as already existing. */
        void notVolume(@NonNull MadeVolume volume);
    }

    /**
     * A volume a landing made.
     *
     * @param pool its storage pool, null on a daemon whose volumes live in no pool (Docker's)
     */
    record MadeVolume(@Nullable String pool, @NonNull String name) {
    }
}
