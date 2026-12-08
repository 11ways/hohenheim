package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.server.runtime.ExecFrames;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * One command holding its sandbox's use lease until it is closed: a sandbox runs one command or moves one file at a
 * time, whatever its tier.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface SandboxRun extends AutoCloseable {

    /**
     * Runs the command, its output handed to {@code frames} as it arrives.
     *
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal in the contract's words
     */
    Sandboxes.@NonNull ExecOutcome run(@NonNull ExecFrames frames);

    /** @return whether the sandbox was stopped and started for this command */
    boolean started();

    @Override
    void close();
}
