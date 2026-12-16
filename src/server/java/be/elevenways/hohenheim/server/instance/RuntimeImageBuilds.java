package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.build.BuildLog;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE built runtime image a release stands on: a runtime image built ONCE per server and recipe, under a name its
 * recipe addresses, and an application's release image made of it plus the application's own file.
 *
 * AIDEV-NOTE: a release adds its file by a daemon commit ({@link DockerClient#commitContainer}) of a container made
 * from the built image and never started, so a release runs no package manager, reaches no network and cannot fail
 * on a mirror. Until 2026-12-16 every release ran the runtime image's whole recipe in kaniko with {@code COPY app.jar}
 * appended (kaniko cannot start FROM an image only the daemon holds), which on Gobelijn took 8 to 15 minutes per
 * release, failed on Ubuntu's mirrors and ran under the APP's build limits.
 *
 * AIDEV-NOTE: the release image is addressed by what it is made of (the built image's id and the file's digest), so a
 * release whose image is already on the daemon (a variable changed, a restart that makes a release, a redeploy)
 * finds it by that tag and makes nothing: the variables are the container's environment, never the image's content.
 *
 * AIDEV-NOTE: the built image lives under {@link #REPOSITORY}, never under the runtime image's own
 * {@code docker_image} tag, which a workspace builds once by tag (RuntimeImages.ensurePresent) and the image
 * cleanup must not take as one of these. An image of an older recipe is removed by the image cleanup once no
 * release still records it ({@link #keptBaseIds}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RuntimeImageBuilds {

    /** The repository every built runtime image of a server is tagged in, one name per runtime image. */
    public static final String REPOSITORY = "hohenheim-runtime/";

    /** Where a release records the id of the built runtime image it stands on. */
    public static final String RELEASE_BASE = "runtime_image_base";

    /** The folder an application's file lands in, the runtime images' workdir its default command runs in. */
    static final String APP_DIRECTORY = "/home/site";

    /** The name an application's file lands under, the one the runtime images' default command starts. */
    static final String APP_FILE = "app.jar";

    /** How many hex characters of a recipe or input digest a tag carries. */
    private static final int TAG_DIGITS = 16;

    /** One build of a runtime image at a time per server and recipe: two releases needing it wait for one build. */
    private static final ConcurrentHashMap<String, Object> BUILDING = new ConcurrentHashMap<>();

    private RuntimeImageBuilds() {
    }

    /**
     * A runtime image as a server holds it built.
     *
     * @param reference the tag its recipe addresses
     * @param imageId   its content-addressed id
     * @param buildId   the build that made it now, null when the server already held it
     */
    public record Built(@NonNull String reference, @NonNull String imageId, @Nullable Integer buildId) {
    }

    /**
     * A release's image: the built runtime image with the application's file.
     *
     * @param imageId the release image's content-addressed id
     * @param buildId its build record
     * @param base    the built runtime image it stands on
     */
    public record Composed(@NonNull String imageId, int buildId, @NonNull Built base) {
    }

    /**
     * @return the tag the runtime image's current recipe is built under on every server: {@link #REPOSITORY}, its
     *         name and the recipe's digest
     */
    public static @NonNull String reference(@NonNull Row image) {
        String name = String.valueOf((Object) image.get(RuntimeImageModel.NAME)).toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9._-]+", "-");
        return REPOSITORY + name + ":" + RuntimeImages.contextFingerprint(image).substring(0, TAG_DIGITS);
    }

    /**
     * The runtime image built on the server, building it there first when it is not.
     *
     * @throws Violations {@code runtime_image_build_failed} naming why it could not be built
     */
    public static @NonNull Built ensure(@NonNull Row image, @NonNull String serverName, @NonNull DockerClient docker) {
        String reference = reference(image);
        String held = imageIdOf(docker, reference);
        if (held != null) {
            return new Built(reference, held, null);
        }
        synchronized (lockOf(serverName, reference)) {
            held = imageIdOf(docker, reference);
            return held != null ? new Built(reference, held, null) : buildNow(image, serverName, reference, docker);
        }
    }

    /**
     * Build the runtime image on the server from its recipe, whether or not the server holds it: its first build, or
     * a refresh that takes the packages' current versions (security updates). Its own build limits apply
     * ({@link RuntimeImages#buildQuota}), never an application's.
     *
     * @throws Violations {@code runtime_image_build_failed} naming why it could not be built
     */
    public static @NonNull Built build(@NonNull Row image, @NonNull String serverName, @NonNull DockerClient docker) {
        String reference = reference(image);
        synchronized (lockOf(serverName, reference)) {
            return buildNow(image, serverName, reference, docker);
        }
    }

    /** {@link #build}'s work; the caller holds its server's and recipe's lock. */
    private static @NonNull Built buildNow(@NonNull Row image, @NonNull String serverName, @NonNull String reference,
                                           @NonNull DockerClient docker) {
        SandboxedBuilds.Result built = RuntimeImages.buildDockerImage(image, serverName, reference, docker);
        return new Built(reference, Objects.requireNonNull(built.imageId()), built.buildId());
    }

    /** @return the one lock of a server's build of one recipe: a handful per server, one per recipe it built */
    private static @NonNull Object lockOf(@NonNull String serverName, @NonNull String reference) {
        return BUILDING.computeIfAbsent(serverName + "\n" + reference, key -> new Object());
    }

    /**
     * The image of an application's release: the runtime image built on the server, building it first when it is
     * not, with the application's file laid over it, or the image already made of exactly those.
     *
     * @param digest the file's sha256, which names it
     * @throws Violations {@code runtime_image_build_failed} when the runtime image cannot be built, or
     *                    {@code application_image_build_failed} when the file cannot be laid over it
     */
    public static @NonNull Composed release(@NonNull Row application, @NonNull Row image, @NonNull String serverName,
                                            @NonNull DockerClient docker, @NonNull Path artifact,
                                            @NonNull String digest) {
        int applicationId = application.get(InstanceModel.ID);
        long asked = Now.millis();
        Built base = ensure(image, serverName, docker);
        long waited = Now.millis() - asked;
        String name = String.valueOf((Object) image.get(RuntimeImageModel.NAME));
        String repository = ControllerScope.handle(ControllerScope.KIND_INSTANCE, applicationId);
        String tag = "on-" + SecureTokens.sha256Hex(base.imageId() + "\n" + digest).substring(0, TAG_DIGITS);
        BuildRequest request = new BuildRequest(InstanceModel.MODEL_ID, applicationId,
            BuildOperationModel.KIND_ARTIFACT, artifact, null, repository + ":" + tag, Map.of(), digest, null,
            BuildQuota.fromSettings());
        SandboxedBuilds.Result result = new SandboxedBuilds(docker, serverName).runOnDaemon(request,
            (buildId, log) -> {
                log.line(base.buildId() == null
                    ? "[hohenheim] runtime image " + name + " is built on " + serverName + " as " + base.reference()
                        + " (" + base.imageId() + "): nothing is installed and nothing is downloaded"
                    : "[hohenheim] runtime image " + name + " was not built on " + serverName + " yet: built it first"
                        + " as " + base.reference() + " (" + base.imageId() + ") in build " + base.buildId() + ", "
                        + waited / 1000 + " s");
                return layered(docker, base, repository, tag, artifact, buildId, log);
            });
        if (!result.succeeded() || result.imageId() == null) {
            throw Violations.ofField("settings.image", repository + ":" + tag,
                HohenheimMicrocopy.VIOLATIONS.of("application_image_build_failed")
                    .withArg("reason", result.failureReason() != null ? result.failureReason() : result.status()));
        }
        return new Composed(result.imageId(), result.buildId(), base);
    }

    /**
     * @return the release image {@code repository:tag}: the one the daemon holds, else the built runtime image with
     *         the file committed over it by a container that never starts
     */
    private static @NonNull String layered(@NonNull DockerClient docker, @NonNull Built base,
                                           @NonNull String repository, @NonNull String tag, @NonNull Path artifact,
                                           int buildId, @NonNull BuildLog log) throws IOException {
        String held = imageIdOf(docker, repository + ":" + tag);
        if (held != null) {
            log.line("[hohenheim] the release image " + repository + ":" + tag + " of this file on this runtime image"
                + " is already on the server (" + held + "): nothing was made");
            return held;
        }
        String container = ControllerScope.handle(ControllerScope.KIND_BUILD, buildId);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("Image", base.imageId());
        spec.put("Cmd", List.of("/bin/true"));
        spec.put("Labels", OwnerLabels.of(BuildOperationModel.MODEL_ID, buildId));
        spec.put("HostConfig", new LinkedHashMap<>(Map.of("NetworkMode", "none")));
        docker.createContainer(container, spec, ContainerHardening.STRICT);
        try {
            // From the root, so an image without the folder gets it made (root's 0755) and one with it keeps its own.
            docker.putArchiveFile(container, "/", artifact, APP_DIRECTORY.substring(1) + "/" + APP_FILE,
                new Tar.Owner(0, 0));
            String imageId = docker.commitContainer(container, repository, tag, configOf(docker, base));
            log.line("[hohenheim] laid " + APP_FILE + " over it at " + APP_DIRECTORY + " as " + repository + ":" + tag
                + " (" + imageId + ")");
            return imageId;
        } finally {
            try {
                docker.removeContainer(container, true);
            } catch (IOException leftover) {
                Blast.log("RUNTIME IMAGE: could not remove", container, "-", leftover.getMessage());
            }
        }
    }

    /** @return the built runtime image's own config, which the release image keeps as it is */
    @SuppressWarnings("unchecked")
    private static @NonNull Map<String, Object> configOf(@NonNull DockerClient docker, @NonNull Built base)
            throws IOException {
        Object config = docker.inspectImage(base.imageId()).get("Config");
        return config instanceof Map<?, ?> map ? new LinkedHashMap<>((Map<String, Object>) map) : new LinkedHashMap<>();
    }

    /**
     * The built runtime images the image cleanup keeps on a server: every runtime image's current one (by its tag),
     * and every one a release on that server still records it stands on (by its id), whatever its recipe.
     *
     * @return the current tags and the recorded ids
     */
    public static @NonNull Kept keptOn(@NonNull String serverName) {
        Set<String> references = new LinkedHashSet<>();
        for (Row image : Models.get(RuntimeImageModel.class).find().all()) {
            try {
                references.add(reference(image));
            } catch (RuntimeException noRecipe) {
                // An image with no packaged recipe is never built here, so nothing of it is to keep.
            }
        }
        return new Kept(references, keptBaseIds(serverName));
    }

    /**
     * What the image cleanup keeps of the built runtime images on one server.
     *
     * @param references every runtime image's current tag
     * @param imageIds   the built runtime images releases still record
     */
    public record Kept(@NonNull Set<String> references, @NonNull Set<String> imageIds) {
    }

    /** @return the ids of the built runtime images the live releases on the server record they stand on */
    static @NonNull Set<String> keptBaseIds(@NonNull String serverName) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        Set<String> ids = new LinkedHashSet<>();
        if (server == null) {
            return ids;
        }
        int serverId = HostModel.canonicalHostId(server.get(HostModel.ID));
        for (Row release : Models.get(InstanceModel.class).find()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString())).all()) {
            if (HostModel.canonicalHostId(release.get(InstanceModel.HOST_ID)) == serverId) {
                String base = trimmed(InstanceModel.settingsOf(release).get(RELEASE_BASE));
                if (!base.isEmpty()) {
                    ids.add(base);
                }
            }
        }
        return ids;
    }

    /** @return the id of the image the daemon holds under {@code reference}, null when it holds none */
    private static @Nullable String imageIdOf(@NonNull DockerClient docker, @NonNull String reference) {
        try {
            Object id = docker.inspectImage(reference).get("Id");
            return id instanceof String text && !text.isBlank() ? text : null;
        } catch (IOException absent) {
            return null;
        }
    }
}
