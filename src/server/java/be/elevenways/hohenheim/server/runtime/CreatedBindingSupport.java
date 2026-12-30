package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * The half of the driver seam that reads what a created workload's own configuration asks the daemon for, which a
 * start of that container keeps whatever was claimed or given since: its host bindings, host folders and groups.
 *
 * AIDEV-NOTE: a container on another machine, or made here before 2026-12-30, has {@code "HostPort":""} and the port the
 * daemon picked recorded as its claim (DockerInstanceRuntime.numbered); started again, such a container
 * binds whatever port is free (R16 B1). Only this configuration tells it apart from a container made on its claim
 * before it runs.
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

    /**
     * Whether the container was created with exactly the host folders, their read-only flags and the extra groups a
     * create of this spec would give it: a shared folder given or taken away since reaches it only when made again.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdWithBinds(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Whether the container holds what a network's way out is given (GatewayRole) exactly when its app is that now:
     * an app that became or stopped being the way out takes the change only when made again.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdInRole(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Whether the container was created with exactly the device files a create of this spec would give it, in the
     * groups owning them: a device given, taken back or made to compute since reaches it only when made again.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdWithDevices(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Whether the container's connection is the network a create of this spec would make it on, and every network it
     * is joined to still stands: a daemon starts no container whose network was removed, or made again, meanwhile.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdOnNetworks(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Whether the container holds the memory, swap, cpu and process limits a create of this spec would give it.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdWithLimits(@NonNull InstanceSpec spec) throws IOException;

    /**
     * Whether the container's environment holds every value a create of this spec would give it; what it holds beside
     * them (its image's own, a variable taken away since) is not told apart.
     *
     * @throws IOException when the workload is absent or the daemon unreachable
     */
    boolean createdWithEnvironment(@NonNull InstanceSpec spec) throws IOException;
}
