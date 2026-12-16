package be.elevenways.hohenheim.test.application;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerReclaim;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.docker.RemoteDocker;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A runtime image built once on the live remote host's real daemon (Daystrom) through the real build sandbox, and
 * releases laid over it by the daemon's commit: the recipe's package downloads run in the image's build only, a
 * release and a release of the same file again run none, a recipe change builds a new image, and the image cleanup
 * keeps the old one while a release records it and removes it once none does.
 *
 * AIDEV-NOTE: every Daystrom name this class makes starts with {@code ri1-} (its server row, its runtime images under
 * hohenheim-runtime/ri1-..., its check container), except the release images, which carry their application's
 * controller handle as every release image does; the class removes them all. The timings it prints are the measured
 * answer to "how long does a release on a runtime image take" (RI1).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the enrolled remote host; runs via `zenit-dev test --all`
class RuntimeImageReleaseLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** The server row the build sandbox's policy reads its host through. */
    private static final String SERVER = "ri1-daystrom";

    @TempDir
    Path files;

    @Test
    void aRuntimeImageIsBuiltOnceAndAReleaseOnlyAddsItsFile() throws IOException {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        Path artifact = this.files.resolve("app.jar");
        Files.writeString(artifact, "ri1-release-one", StandardCharsets.UTF_8);
        Boolean nftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        // The build sandbox enforces its network policy in the host's kernel, as on every live server.
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        try {
            RemoteDocker.live(APP, remote, SERVER, () -> journey(remote.docker(), artifact));
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, nftables);
        }
    }

    private static void journey(@NonNull DockerClient docker, @NonNull Path artifact) throws IOException {
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "ri1-debian");
        image.set(RuntimeImageModel.ENABLED, true);
        image.set(RuntimeImageModel.DOCKER_IMAGE, "ri1/debian:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/debian-13");
        image.set(RuntimeImageModel.WORKDIR, "/home/site");
        Models.get(RuntimeImageModel.class).save(image);
        Row application = Models.get(InstanceModel.class).createEmptyRow();
        application.set(InstanceModel.NAME, "ri1-app");
        application.set(InstanceModel.KIND, ApplicationKind.ID.toString());
        application.set(InstanceModel.HOST_ID, HostModel.localHostId());
        Models.get(InstanceModel.class).save(application);
        String digest = "d".repeat(64);
        String oldReference = RuntimeImageBuilds.reference(image);
        String newReference = null;
        String release = null;
        try {
            // 1. The first need on the server builds the runtime image from its recipe, its package downloads in
            //    that build.
            long started = Now.millis();
            RuntimeImageBuilds.Built built = RuntimeImageBuilds.ensure(image, SERVER, docker);
            long buildMs = Now.millis() - started;
            assertThat(built.buildId()).as("step 1: built now").isNotNull();
            assertThat(logOf(built.buildId())).as("step 1: THE ASSERTION, the recipe downloaded its packages")
                .contains("Get:");
            System.out.println("RI1 TIMING: runtime image built in " + buildMs + " ms as " + built.reference());

            // 2. Asked again, the server holds it: nothing is built.
            started = Now.millis();
            RuntimeImageBuilds.Built again = RuntimeImageBuilds.ensure(image, SERVER, docker);
            System.out.println("RI1 TIMING: runtime image found built in " + (Now.millis() - started) + " ms");
            assertThat(List.of(String.valueOf(again.buildId()), again.imageId()))
                .as("step 2: THE ASSERTION, the same image, no build").containsExactly("null", built.imageId());

            // 3. A release lays the file over it: no package download, and the image holds the file.
            started = Now.millis();
            RuntimeImageBuilds.Composed first = RuntimeImageBuilds.release(application, image, SERVER, docker,
                artifact, digest);
            long releaseMs = Now.millis() - started;
            release = first.imageId();
            System.out.println("RI1 TIMING: release image made in " + releaseMs + " ms as " + release);
            String releaseLog = logOf(first.buildId());
            System.out.println("RI1 RELEASE LOG:\n" + releaseLog);
            assertThat(releaseLog).as("step 3: THE ASSERTION, nothing installed, nothing downloaded")
                .contains("nothing is installed and nothing is downloaded").doesNotContain("Get:");
            assertThat(fileIn(docker, release)).as("step 3: the release image holds the file")
                .contains("ri1-release-one");
            assertThat(first.base().imageId()).as("step 3: on the built runtime image").isEqualTo(built.imageId());

            // 4. The same file again (a variable change, a restart that makes a release): the image is found.
            started = Now.millis();
            RuntimeImageBuilds.Composed second = RuntimeImageBuilds.release(application, image, SERVER, docker,
                artifact, digest);
            System.out.println("RI1 TIMING: release of the same file in " + (Now.millis() - started) + " ms");
            assertThat(second.imageId()).as("step 4: THE ASSERTION, the same image").isEqualTo(release);
            assertThat(logOf(second.buildId())).as("step 4: and nothing was made").contains("nothing was made");

            // 5. The recipe changes: a new image is built, the old one is still there.
            image.set(RuntimeImageModel.BUILD_CONTEXT, "images/static");
            Models.get(RuntimeImageModel.class).save(image);
            newReference = RuntimeImageBuilds.reference(image);
            started = Now.millis();
            RuntimeImageBuilds.Built rebuilt = RuntimeImageBuilds.ensure(image, SERVER, docker);
            System.out.println("RI1 TIMING: new recipe built in " + (Now.millis() - started) + " ms as "
                + rebuilt.reference());
            assertThat(List.of(rebuilt.reference().equals(oldReference), rebuilt.buildId() != null))
                .as("step 5: THE ASSERTION, a new image of its own, built").containsExactly(false, true);
            assertThat(held(docker, oldReference)).as("step 5: the old one stays").isTrue();

            // 6. The image cleanup keeps the old image while a release records it, then removes it once none does,
            //    the current recipe's image kept throughout.
            RuntimeImageBuilds.Kept kept = RuntimeImageBuilds.keptOn(SERVER);
            DockerReclaim reclaim = new DockerReclaim(docker, Duration.ZERO, false, null);
            reclaim.reclaimRepositories(RuntimeImageBuilds.REPOSITORY, kept.references(), Set.of(built.imageId()),
                Now.instant());
            assertThat(List.of(held(docker, oldReference), held(docker, newReference)))
                .as("step 6: both kept while a release records the old one").containsExactly(true, true);
            docker.removeImage(release, false);
            release = null;
            DockerReclaim.Outcome swept = reclaim.reclaimRepositories(RuntimeImageBuilds.REPOSITORY,
                kept.references(), kept.imageIds(), Now.instant());
            System.out.println("RI1 CLEANUP: " + swept);
            assertThat(List.of(held(docker, oldReference), held(docker, newReference)))
                .as("step 6: THE ASSERTION, the old recipe's image goes, the current one stays")
                .containsExactly(false, true);
        } finally {
            for (String leftover : new String[] {release, oldReference, newReference}) {
                if (leftover != null) {
                    try {
                        docker.removeImage(leftover, true);
                    } catch (IOException gone) {
                        // Removed by the journey itself.
                    }
                }
            }
        }
    }

    /** @return the build's stored log */
    private static @NonNull String logOf(Integer buildId) {
        Row build = Models.get(BuildOperationModel.class).findById(buildId);
        return String.valueOf((Object) build.get(BuildOperationModel.LOG));
    }

    /** @return what the image holds at /home/site/app.jar, read through a container made from it and never started */
    private static @NonNull String fileIn(@NonNull DockerClient docker, @NonNull String imageId) throws IOException {
        String container = docker.createContainer("ri1-check", Map.of("Image", imageId, "Cmd", List.of("/bin/true")),
            ContainerHardening.STRICT);
        try {
            return new String(docker.getArchiveFile(container, "/home/site/app.jar", 4096), StandardCharsets.UTF_8);
        } finally {
            docker.removeContainer(container, true);
        }
    }

    private static boolean held(@NonNull DockerClient docker, @NonNull String reference) {
        try {
            docker.inspectImage(reference);
            return true;
        } catch (IOException absent) {
            return false;
        }
    }
}
