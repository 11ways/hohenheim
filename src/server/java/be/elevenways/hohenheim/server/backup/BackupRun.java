package be.elevenways.hohenheim.server.backup;

import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What one backup of an app reports into while it runs: the four steps of its run (snapshot, send, find, keep), its
 * progress, a person's stop, and what takes it up again after a restart.
 *
 * AIDEV-NOTE: a backup a schedule or a test asks has no run and reports into {@link #SILENT}; the background run of
 * the app's Back up now hands its own (InstanceOperationHandlers), and so does that run's resumer after a restart.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public interface BackupRun {

    /** Finishes the current step with the line drawn under it. */
    void stepDone(@NonNull Microcopy detail);

    /** Passes the current step: nothing was owed (an append-only repository removes nothing). */
    void stepSkipped();

    /** Passes the current step although it was wanted, saying why. */
    void stepUndone(@NonNull Microcopy why);

    /** Says how far the current step is. */
    void progress(@NonNull Microcopy line);

    /** States what the run achieved. */
    void outcome(@NonNull Microcopy outcome);

    /** Runs {@code listener} once a person asks the run to stop; at once when that was asked already. */
    void onStop(@NonNull Runnable listener);

    /** @return whether a person asked the run to stop */
    boolean stopAsked();

    /** Keeps the backup row the run sends, so a restart takes the run up again from it. */
    void following(int backupId);

    /** The run of a backup nobody watches. */
    BackupRun SILENT = new BackupRun() {
        @Override
        public void stepDone(@NonNull Microcopy detail) {
        }

        @Override
        public void stepSkipped() {
        }

        @Override
        public void stepUndone(@NonNull Microcopy why) {
        }

        @Override
        public void progress(@NonNull Microcopy line) {
        }

        @Override
        public void outcome(@NonNull Microcopy outcome) {
        }

        @Override
        public void onStop(@NonNull Runnable listener) {
        }

        @Override
        public boolean stopAsked() {
            return false;
        }

        @Override
        public void following(int backupId) {
        }
    };
}
