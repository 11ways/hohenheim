package be.elevenways.hohenheim.server.application;

import be.elevenways.protoblast.server.thread.KeyedLocks;

import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The intra-process locks a PREVIEW convergence serializes on: one per
 * (application, ref), so two threads building the same preview queue instead of racing.
 *
 * AIDEV-NOTE: nothing else in the controller can stand in for this, which is why a
 * release converge raced itself for so long. {@code ApplicationReleases.install()} is
 * synchronized on the CLASS and only guards installation; {@code HostLeases} is an
 * inter-CONTROLLER fence acquired once and then held for the process lifetime, so
 * "we hold host X" never means "we are idle on X". The RELEASE lane's application key moved
 * to {@code InstanceOperationLock}, the one per-record operation lock every
 * instance verb now takes -- the application IS an instance record, so its checkout,
 * converge, rollback, drain and backup serialize there with a stop or destroy of the same
 * record. A preview has no record to key on until its first build mints one, which is why
 * it keeps this lock.
 *
 * AIDEV-NOTE: the two key spaces are deliberately DISJOINT. A preview builds its own
 * hostname's workload and touches none of the application's release roles, so it keys on
 * (application, ref) and a preview build never blocks a production deploy; the release
 * lane keys on the application alone, because "which release serves" is one
 * application-wide decision. Lock ORDER where both are held: the application's operation
 * lock first (an application delete tears its previews down), then this lock, then the
 * preview instance's operation lock -- nothing holding a preview's lock takes an
 * application's lock.
 */
public final class ConvergenceLocks {

    private static final KeyedLocks<Preview> LOCKS = new KeyedLocks<>();

    /** One application's preview of one ref. */
    private record Preview(int applicationId, @NonNull String ref) {
    }

    private ConvergenceLocks() {
    }

    /** Takes the lock every preview deploy/teardown of one (application, ref) serializes on, until it is closed. */
    public static KeyedLocks.@NonNull Held holdPreview(int applicationId, @NonNull String ref) {
        return LOCKS.hold(new Preview(applicationId, ref));
    }
}
