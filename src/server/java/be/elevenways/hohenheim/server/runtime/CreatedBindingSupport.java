package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * The half of the driver seam that reads the host bindings a created workload's own configuration asks the daemon for:
 * what a start of that container binds, whatever was claimed for it since.
 *
 * AIDEV-NOTE: an older Hohenheim created a container with {@code "HostPort":""} and recorded the port the daemon picked
 * as its claim; started again, such a container binds whatever port is free (R16 B1). Only this configuration tells it
 * apart from a container made on its claim before it runs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface CreatedBindingSupport {

    /**
     * The bindings the container was created with, one per published container port; a host port of 0 leaves the pick
     * to the daemon.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    @NonNull List<InstanceStatus.PublishedPort> createdBindings(@NonNull String handle) throws IOException;
}
