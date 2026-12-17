package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.build.BuildQuota;
import be.elevenways.hohenheim.server.build.BuildRequest;
import be.elevenways.hohenheim.server.build.SandboxedBuilds;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The image every Borg helper runs: {@code images/borg}, built on the server that runs it through Hohenheim's own
 * builder, tagged by a hash of its packaged context.
 *
 * AIDEV-NOTE: no runtime image row: nothing picks it, so nothing lists it. Its build is recorded as a build of the
 * server it is made on (BuildOperationModel, owner the server's row), with the sandbox's network policy, quota and log
 * as every other build. Builds on one server wait for each other: the build log refuses two at once for one owner.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgImage {

    /** The packaged build context. */
    static final String BUILD_CONTEXT = "images/borg";

    /** One lock per server, so two helpers starting at once build the image once. */
    private static final Map<String, Object> BUILDING = new ConcurrentHashMap<>();

    private BorgImage() {
    }

    /** @return the image reference, tagged by a hash of the packaged context: an edit of the image is a new tag */
    public static @NonNull String reference() {
        return "hohenheim-borg:" + Fingerprint.VALUE;
    }

    /** The context's hash, read once: a jar does not change under a running server. */
    private static final class Fingerprint {
        static final String VALUE = RuntimeImages.contextFingerprint(BUILD_CONTEXT, "borg").substring(0, 16);
    }

    /**
     * Makes the image present on the server, building it there when its daemon does not have it.
     *
     * @return the image reference
     * @throws IOException naming why it could not be built
     */
    public static @NonNull String ensure(@NonNull DockerClient docker, @NonNull String serverName) throws IOException {
        String reference = reference();
        if (present(docker, reference)) {
            return reference;
        }
        synchronized (BUILDING.computeIfAbsent(serverName, name -> new Object())) {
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

    private static boolean present(@NonNull DockerClient docker, @NonNull String reference) {
        try {
            docker.inspectImage(reference);
            return true;
        } catch (IOException absent) {
            return false;
        }
    }
}
