package be.elevenways.hohenheim.server.auth;

import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A per-thread NESTABLE scope flag: THE shape of every "this thread runs inside X" marker of Hohenheim's write rules.
 *
 * AIDEV-NOTE: one mechanism for every marker (TenantWrites' authorized operation and database allocation,
 * SystemVariables' own writes); they were copies of the same depth counter. It is a depth counter, not a boolean, so a
 * nested scope leaving never ends the outer one, and it restores in a finally, because an unbalanced scope would leave
 * the whole thread inside it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ThreadScope {

    private final ThreadLocal<Integer> depth = ThreadLocal.withInitial(() -> 0);

    /** Runs {@code body} inside the scope. */
    public void run(@NonNull Runnable body) {
        this.depth.set(this.depth.get() + 1);
        try {
            body.run();
        } finally {
            int remaining = this.depth.get() - 1;
            if (remaining <= 0) {
                this.depth.remove();
            } else {
                this.depth.set(remaining);
            }
        }
    }

    /** @return whether this thread runs inside the scope */
    public boolean isActive() {
        boolean active = this.depth.get() > 0;
        if (!active) {
            // get() planted the initial value; do not leave an entry behind on the thread.
            this.depth.remove();
        }
        return active;
    }
}
