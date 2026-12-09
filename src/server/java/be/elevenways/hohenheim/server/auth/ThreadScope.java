package be.elevenways.hohenheim.server.auth;

import java.util.HashMap;
import java.util.Map;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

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

    /**
     * {@link ThreadScope} per key: this thread runs inside the scope of one key (a record id) and of no other.
     *
     * @param <K> the key type, compared by {@code equals}
     */
    public static final class Keyed<K> {

        private final ThreadLocal<Map<K, Integer>> depths = new ThreadLocal<>();

        /** Runs {@code body} inside the scope of {@code key}. */
        public void run(@NonNull K key, @NonNull Runnable body) {
            Map<K, Integer> held = this.depths.get();
            if (held == null) {
                held = new HashMap<>();
                this.depths.set(held);
            }
            held.merge(key, 1, Integer::sum);
            try {
                body.run();
            } finally {
                if (held.merge(key, -1, Integer::sum) <= 0) {
                    held.remove(key);
                }
                if (held.isEmpty()) {
                    this.depths.remove();
                }
            }
        }

        /** @return whether this thread runs inside the scope of {@code key} */
        public boolean isActive(@Nullable K key) {
            Map<K, Integer> held = this.depths.get();
            return key != null && held != null && held.containsKey(key);
        }
    }
}
