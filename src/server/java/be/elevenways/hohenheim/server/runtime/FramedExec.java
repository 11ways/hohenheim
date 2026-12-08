package be.elevenways.hohenheim.server.runtime;

/**
 * What one command handed to an {@link ExecFrames} sink ended with: its exit code, or that its deadline ended it first
 * (exit code -1).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record FramedExec(int exitCode, boolean timedOut) {}
