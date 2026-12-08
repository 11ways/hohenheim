package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.server.runtime.ExecWriteBound;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * Lowers the write bound of every command lane ({@link ExecWriteBound}: a streamed sandbox command's, an Incus guest
 * command's sink) for one live step, so its cut is proven in seconds.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxStreamBound implements AutoCloseable {

    private final Duration saved;

    private SandboxStreamBound(@NonNull Duration saved) {
        this.saved = saved;
    }

    /** @return the bound lowered to {@code bound} until this closes */
    public static @NonNull SandboxStreamBound lowered(@NonNull Duration bound) {
        return new SandboxStreamBound(ExecWriteBound.setForTesting(bound));
    }

    @Override
    public void close() {
        ExecWriteBound.setForTesting(this.saved);
    }
}
