package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * How a task sandbox is confined: a member of {@link SandboxRuntimes}, stored on the sandbox by its token.
 *
 * AIDEV-NOTE: a member says only what differs between confinements, the hardening profile its container is created
 * with; making the folder, running a command and moving a file are the same Docker calls for every member. A gVisor
 * member is a profile that also names the runsc runtime, never a second lane.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface SandboxRuntime {

    /** @return the token a sandbox row stores; never changes once a row holds it */
    @NonNull String token();

    /** @return what an operator reads for it */
    @NonNull Microcopy label();

    /** @return the profile a sandbox of this runtime is created with, holding it to {@code confinement} */
    ContainerHardening.@NonNull Profile profile(ContainerHardening.@NonNull Confinement confinement);
}
