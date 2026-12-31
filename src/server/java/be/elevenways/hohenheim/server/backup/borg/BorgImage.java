package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.server.thread.KeyedLocks;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The image every Borg helper runs: {@code images/borg}, built on the server that runs it through Hohenheim's own
 * builder, tagged by a hash of its packaged context.
 *
 * AIDEV-NOTE: no runtime image row: nothing picks it, so nothing lists it. Its build is recorded as a build of the
 * server it is made on (BuildOperationModel, owner the server's row), with the sandbox's network policy, quota and log
 * as every other build. Builds on one server wait for each other: the build log refuses two at once for one owner.
 *
 * AIDEV-NOTE: a build takes a minute or more and paces itself, so it never runs inside a write transaction (it held
 * SQLite's one writer and was refused its pace, BG5b 2026-12-17): a Test or a Save that finds no image starts the
 * server's prepare run instead (cms BorgPreparation) and answers at once; a backup's run prepares it as its first step
 * ({@link #prepareInRun}). A new Hohenheim with another Borg has another tag; the old one goes once no container uses
 * it ({@link #removeOld}).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgImage {

    /** The packaged build context. */
    static final String BUILD_CONTEXT = "images/borg";

    /** The repository every tag of the image is under. */
    private static final String REPOSITORY = "hohenheim-borg";

    /** About how long a build takes where the pinned archive must be fetched (measured 45 s on Daystrom). */
    public static final Duration BUILD_TAKES = Duration.ofMinutes(2);

    /** One lock per server, so two helpers starting at once build the image once. */
    private static final KeyedLocks<String> BUILDING = new KeyedLocks<>();

    /** The reference a test put in place of the packaged one, null for none. */
    private static volatile @Nullable String replaced;

    private BorgImage() {
    }

    /** The end of a test's {@link #replaceReferenceForTesting}. */
    public interface Replacement extends AutoCloseable {
        @Override
        void close();
    }

    /** @return the image reference, tagged by a hash of the packaged context: an edit of the image is a new tag */
    public static @NonNull String reference() {
        String test = replaced;
        return test != null ? test : REPOSITORY + ":" + Fingerprint.VALUE;
    }

    /**
     * Puts another reference, of another repository, in place of the packaged one for this process: a server whose
     * Docker lacks the image, built from the same context, without taking the real one from other processes.
     *
     * @return what puts the packaged reference back
     */
    public static @NonNull Replacement replaceReferenceForTesting(@NonNull String reference) {
        if (reference.startsWith(REPOSITORY + ":")) {
            throw new IllegalArgumentException("A replaced Borg image lives under another repository than "
                + REPOSITORY + ", whose former tags its sweep would remove");
        }
        replaced = reference;
        return () -> replaced = null;
    }

    /** The context's hash, read once: a jar does not change under a running server. */
    private static final class Fingerprint {
        static final String VALUE = RuntimeImages.contextFingerprint(BUILD_CONTEXT, "borg").substring(0, 16);
    }

    /** The Borg version the packaged image pins, read once from its Dockerfile, its one home. */
    private static final class Pinned {
        static final @Nullable String VERSION = readVersion();

        private static @Nullable String readVersion() {
            try (InputStream file = BorgImage.class.getResourceAsStream("/hohenheim-images/borg/Dockerfile")) {
                if (file == null) {
                    return null;
                }
                for (String line : new String(file.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                    if (line.startsWith("ARG BORG_VERSION=")) {
                        String version = line.substring("ARG BORG_VERSION=".length()).strip();
                        return version.isEmpty() ? null : version;
                    }
                }
                return null;
            } catch (IOException unread) {
                Blast.log("BORG: the packaged Dockerfile could not be read:", unread.getMessage());
                return null;
            }
        }
    }

    /** @return the Borg version the image carries (1.4.5), null when the packaged context does not say */
    public static @Nullable String version() {
        return Pinned.VERSION;
    }

    /**
     * @return whether the server's Docker holds the image now
     * @throws IOException when the server runs no Docker Hohenheim reaches now: whether it is there is not known
     */
    public static boolean present(@NonNull String serverName) throws IOException {
        return present(BorgHelper.dockerOf(serverName), reference());
    }

    /** @return the minutes a build takes about, as words say it */
    public static long minutes() {
        return BUILD_TAKES.toMinutes();
    }

    /**
     * Makes the image present on the server, building it there when its daemon does not have it.
     *
     * @return the image reference
     * @throws IOException naming why it could not be built, or that it is absent and the caller holds a write
     *                     transaction, in which nothing is built
     */
    public static @NonNull String ensure(@NonNull DockerClient docker, @NonNull String serverName) throws IOException {
        String reference = reference();
        if (present(docker, reference)) {
            return reference;
        }
        if (Models.get(HostModel.class).getResolvedDatasource().hasActiveTransaction()) {
            throw new IOException("Borg is not prepared on " + serverName + " yet, and its image is never built"
                + " inside a write transaction");
        }
        try (KeyedLocks.Held held = BUILDING.hold(serverName)) {
            if (present(docker, reference)) {
                return reference;
            }
            Row server = Models.get(HostModel.class).findByName(serverName);
            if (server == null) {
                throw new IOException("No server named '" + serverName + "' to build the Borg image on");
            }
            Blast.log("BORG:", reference, "is not on", serverName, "- building it from its packaged context");
            Path context = RuntimeImages.materializeContext(BUILD_CONTEXT, "borg");
            try {
                SandboxedBuilds.Result built = new SandboxedBuilds(docker, serverName).run(new BuildRequest(
                    HostModel.MODEL_ID, server.get(HostModel.ID), BuildOperationModel.KIND_DOCKERFILE, context, null,
                    reference, Map.of(), RuntimeImages.contextFingerprint(BUILD_CONTEXT, "borg"), null,
                    BuildQuota.fromSettings()));
                if (!built.succeeded() || built.imageId() == null) {
                    throw new IOException("The Borg image did not build on " + serverName + ": "
                        + built.failureReason());
                }
            } finally {
                try {
                    FileTrees.delete(context);
                } catch (IOException unremoved) {
                    Blast.log("BORG: could not remove the build context", context.toString(), "-",
                        unremoved.getMessage());
                }
            }
        }
        return reference;
    }

    /**
     * Builds the image on the server when it lacks it, then removes a former Hohenheim's image no container uses: a
     * server's prepare run.
     *
     * @throws IOException naming why it could not be built
     */
    public static void prepare(@NonNull String serverName) throws IOException {
        DockerClient docker = BorgHelper.dockerOf(serverName);
        ensure(docker, serverName);
        removeOld(docker);
    }

    /**
     * A run's first step before any Borg helper of it: the image built on the server when it lacks it, the run told
     * so first (a run may wait; a Test or a Save never builds).
     *
     * @param say takes the line the run shows while it prepares
     * @throws IOException naming why it could not be built
     */
    public static void prepareInRun(@NonNull String serverName, @NonNull Consumer<Microcopy> say)
            throws IOException {
        DockerClient docker = BorgHelper.dockerOf(serverName);
        if (present(docker, reference())) {
            return;
        }
        say.accept(HohenheimMicrocopy.BACKUP_TARGET.of("borg_prepares_first").withArg("server", serverName)
            .withArg("minutes", minutes()));
        ensure(docker, serverName);
    }

    /**
     * Removes every other tag of the image from the server's Docker that no container uses: a former Hohenheim's
     * Borg. One a container still uses is refused by the daemon and stays until a later sweep.
     */
    public static void removeOld(@NonNull DockerClient docker) {
        String current = reference();
        String repository = current.substring(0, current.indexOf(':') + 1);
        try {
            for (Object entry : docker.listImages()) {
                if (!(entry instanceof Map<?, ?> image) || !(image.get("RepoTags") instanceof Iterable<?> tags)) {
                    continue;
                }
                for (Object tag : tags) {
                    String named = String.valueOf(tag);
                    if (!named.startsWith(repository) || named.equals(current)) {
                        continue;
                    }
                    try {
                        docker.removeImage(named, false);
                        Blast.log("BORG: removed the former image", named);
                    } catch (IOException inUse) {
                        Blast.log("BORG: the former image", named, "stays for now -", inUse.getMessage());
                    }
                }
            }
        } catch (IOException unread) {
            Blast.log("BORG: the images could not be listed to remove former ones -", unread.getMessage());
        }
    }

    private static boolean present(@NonNull DockerClient docker, @NonNull String reference) throws IOException {
        try {
            docker.inspectImage(reference);
            return true;
        } catch (DockerClient.ApiException answered) {
            if (answered.isNotFound()) {
                return false;
            }
            throw answered;
        }
    }
}
