package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * Takes one command's output frame by frame, as it arrives: the sink of every command lane, whichever engine runs it.
 *
 * AIDEV-NOTE: one vocabulary for the Docker sandbox's exec (DockerClient.execFramed) and the Incus guest's command
 * lane (GuestCommandSupport); {@link CommandOutput} is the bounded sink both hand an app's answer to. A lane calls it
 * from one thread at a time, never two at once.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@FunctionalInterface
public interface ExecFrames {

    /** @param stderr whether the bytes are the command's standard error */
    void accept(boolean stderr, byte @NonNull [] data) throws IOException;
}
