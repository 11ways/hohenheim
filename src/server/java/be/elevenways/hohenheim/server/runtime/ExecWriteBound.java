package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;
import java.util.Objects;

/**
 * How long one piece of a command's output may wait on its reader before the reader is cut and the command's
 * processes end: one rule for every command lane (the sandbox's streamed answer, the Incus guest's sink).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ExecWriteBound {

    /**
     * AIDEV-NOTE: not final: the one seam a test lowers it through ({@link #setForTesting}), so a cut is proven in
     * seconds; no production code writes it, and it is no setting on purpose.
     */
    private static volatile Duration bound = Duration.ofSeconds(20);

    private ExecWriteBound() {
    }

    public static @NonNull Duration get() {
        return bound;
    }

    /**
     * Lowers the bound for a test.
     *
     * @return the bound it replaced, to set back
     */
    public static @NonNull Duration setForTesting(@NonNull Duration lowered) {
        Duration saved = bound;
        bound = Objects.requireNonNull(lowered, "lowered");
        return saved;
    }
}
