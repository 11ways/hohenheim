package be.elevenways.hohenheim.server.sandbox;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * Lowers the write bound of a streamed sandbox command for one live step, so its cut is proven in seconds.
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
        SandboxStreamBound held = new SandboxStreamBound(SandboxApi.streamWriteBound);
        SandboxApi.streamWriteBound = bound;
        return held;
    }

    @Override
    public void close() {
        SandboxApi.streamWriteBound = this.saved;
    }
}
