package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * One thing a host does not hold yet that a new workload is made from there (its runtime image to build, its image
 * to pull), with the work that makes it present and the words for it while it is made and once it is.
 *
 * AIDEV-NOTE: the kinds answer it ({@link InstanceKindHandler#missingImageOn}) from the same decision their first
 * deploy makes, so a workload that arrives whole (a move's target, before the app stops where it runs) makes present
 * exactly what that deploy would have, and never by a second way to check or to build.
 *
 * @param doing what is being made, while it is
 * @param done  what was made, once it is
 * @param work  makes it present; throws {@link Violations} naming why it could not
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record HostPreparation(@NonNull Microcopy doing, @NonNull Microcopy done, @NonNull Runnable work) {

    /** Something that fetches an image onto a host. */
    @FunctionalInterface
    public interface Pull {

        /** @throws IOException naming why the image could not be fetched */
        void pull() throws IOException;
    }

    /**
     * @return the pull of {@code reference} onto the host {@code serverName} through {@code pull}; its failure refuses
     *         in words naming the image, the host and the daemon's reason
     */
    public static @NonNull HostPreparation pull(@NonNull String serverName, @NonNull String reference,
                                                @NonNull Pull pull) {
        return new HostPreparation(
            HohenheimMicrocopy.INSTANCE.of("host_prepare_pulling_image").withArg("image", reference)
                .withArg("host", serverName),
            HohenheimMicrocopy.INSTANCE.of("host_prepare_pulled_image").withArg("image", reference)
                .withArg("host", serverName),
            () -> {
                try {
                    pull.pull();
                } catch (IOException failed) {
                    throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("image_pull_failed")
                        .withArg("image", reference).withArg("host", serverName)
                        .withArg("reason", HohenheimViolations.reasonOf(failed)));
                }
            });
    }

    /**
     * @return the pull of the Docker image {@code reference} onto the host's daemon when that daemon does not hold it,
     *         as its create would pull it; null when it holds it or no image is named
     */
    public static @Nullable HostPreparation dockerImage(@NonNull String serverName, @Nullable String reference) {
        if (reference == null || reference.isBlank()) {
            return null;
        }
        DockerClient docker = new HostService().clientFor(serverName);
        try {
            docker.inspectImage(reference.trim());
            return null;
        } catch (IOException absent) {
            return pull(serverName, reference.trim(), () -> docker.ensureImage(reference.trim(), null));
        }
    }

    /**
     * Makes it present.
     *
     * @throws Violations naming why it could not
     */
    public void make() {
        this.work.run();
    }
}
