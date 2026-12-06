package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * A daemon's refusal of a port update that left some of the workload's published ports down: they forward nothing
 * whatever its definition still says, so the claims settled after it count them as not published.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PublicationsLeftDown extends IOException {

    private final transient List<InstanceStatus.PublishedPort> down;

    /**
     * @param refusal the daemon's refusal, kept as the cause and its words
     * @param down    the bindings the refused write left down
     */
    public PublicationsLeftDown(@NonNull IOException refusal, @NonNull List<InstanceStatus.PublishedPort> down) {
        super(refusal.getMessage(), refusal);
        this.down = List.copyOf(down);
    }

    /** @return the bindings the refused write left down */
    public @NonNull List<InstanceStatus.PublishedPort> down() {
        return this.down;
    }
}
